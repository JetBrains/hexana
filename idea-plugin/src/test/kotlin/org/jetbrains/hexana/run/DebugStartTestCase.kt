package org.jetbrains.hexana.run

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.impl.CoreProgressManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerManagerListener
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Debug starts with shell scripts instead of a runtime, on the modules of `debugInfo/dwarf-fixtures`. Shell scripts do not
 * run on Windows, so subclasses skip there. Every script that was started is ended after the test.
 */
abstract class DebugStartTestCase : BasePlatformTestCase() {

    private lateinit var folder: File
    private val scripts = CopyOnWriteArrayList<FakeProgram>()
    private val allNotifications = CopyOnWriteArrayList<Notification>()

    /** Every debug session that was started. */
    protected val sessions = CopyOnWriteArrayList<XDebugSession>()

    /** Hexana's own notifications as `title: content`. */
    protected val notifications: List<String>
        get() {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            return allNotifications.filter { it.groupId == "hexana" }.map { "${it.title}: ${it.content}" }
        }

    /** The messages about debug info that was not read completely. */
    protected val debugInfoNotifications: List<String> get() = notifications.filter { it.startsWith("Debug info of ") }

    /** The errors that debug sessions reported. */
    protected val sessionErrors: List<String>
        get() {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            return allNotifications.filter { it.groupId != "hexana" && it.type == NotificationType.ERROR }.map { it.content }
        }

    override fun setUp() {
        super.setUp()
        // A start looks the module up in the VFS. The repository may lie outside the folders that tests are allowed to read.
        VfsRootAccess.allowRootAccess(testRootDisposable, WasmDebugFixtures.directory.path)
        folder = FileUtil.createTempDirectory("debug-start-", null)
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                allNotifications += notification
            }
        })
        connection.subscribe(XDebuggerManager.TOPIC, object : XDebuggerManagerListener {
            override fun processStarted(debugProcess: XDebugProcess) {
                sessions += debugProcess.session
            }
        })
    }

    override fun tearDown() {
        try {
            for (session in sessions) {
                session.stop()
                @Suppress("DEPRECATION")
                session.runContentDescriptor?.let(Disposer::dispose)
            }
            scripts.mapNotNull { it.pid }.forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
            if (sessions.isNotEmpty()) releaseEditorsUntilQuiet()
            FileUtil.delete(folder)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /**
     * A program that writes its process id and its arguments to files, prints [output] and then does what [then] says: by
     * default it stays alive.
     */
    protected fun fakeProgram(name: String, output: String = "", then: String = "exec sleep 600"): FakeProgram {
        val script = File(folder, name)
        val program = FakeProgram(script.path, File(folder, "$name.pid"), File(folder, "$name.arguments"))
        script.writeText(
            """
            |#!/bin/sh
            |case "$*" in
            |  --help | "run --help") cat <<'EOF'
            |$HELP
            |EOF
            |    exit 0 ;;
            |  --version) echo "$name 99.0.0"; exit 0 ;;
            |esac
            |printf '%s\n' "$@" > "${program.argumentsFile.path}"
            |echo $$ > "${program.pidFile.path}.new"
            |mv "${program.pidFile.path}.new" "${program.pidFile.path}"
            |cat <<'EOF'
            |$output
            |EOF
            |$then
            |
            """.trimMargin()
        )
        check(script.setExecutable(true))
        return program.also(scripts::add)
    }

    protected class FakeProgram(val path: String, val pidFile: File, val argumentsFile: File) {
        /** The process id of the last start, null before the first. */
        val pid: Long? get() = if (pidFile.exists()) pidFile.readText().trim().toLong() else null
        val isAlive: Boolean get() = pid?.let { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) } ?: false

        /** The arguments of the last start. */
        val arguments: List<String> get() = argumentsFile.readLines()
    }

    protected fun fakeRuntime(engine: WasmEngine, announces: Boolean = true): FakeProgram = when (engine) {
        WasmEngine.WASMTIME -> fakeProgram("wasmtime", if (announces) "Debugger listening on 127.0.0.1:1" else "")
        WasmEngine.WAMR -> fakeProgram("iwasm", if (announces) "Debug server listening on 127.0.0.1:1" else "")
        else -> error("no fake for $engine")
    }

    /** An LLDB that reads its commands and never answers. */
    protected fun silentLldb(): FakeProgram = fakeProgram("lldb", then = "while read -r line; do :; done")

    /**
     * An LLDB without Python that connects at once, or only when [connects] exists. It answers the questions that
     * [LldbCommunicator] marks with `apropos`.
     */
    protected fun connectingLldb(connects: File? = null): FakeProgram {
        val wait = if (connects == null) "" else "while [ ! -e '${connects.path}' ]; do sleep 0.1; done; "
        return fakeProgram(
            "lldb",
            then = """
                |while read -r line; do
                |  case "${'$'}line" in
                |    "process connect"*) echo asked > "$folder/$ASKED"; ${wait}echo '* thread #1, stop reason = trace' ;;
                |    "apropos "*) echo "No commands found pertaining to '${'$'}{line#apropos }'" ;;
                |    quit) exit 0 ;;
                |  esac
                |done
            """.trimMargin(),
        )
    }

    /** Whether [connectingLldb] got the command to connect. */
    protected val isLldbAskedToConnect: Boolean get() = File(folder, ASKED).exists()

    /** A file of the test that does not exist yet. */
    protected fun newFile(name: String): File = File(folder, name)

    /** A configuration that debugs a fixture [module], for example `broken/unsupported-form`, with [runtime]. */
    protected fun configuration(
        selected: WasmEngine,
        module: String,
        runtime: FakeProgram,
        lldb: String? = null,
    ): WasmRunConfiguration {
        val factory = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
            .configurationFactories.first { it is WasmConfigurationFactory }
        val file = WasmDebugFixtures.file(module)
        return (RunManager.getInstance(project).createConfiguration(file.name, factory).configuration as WasmRunConfiguration).apply {
            engine = selected
            wasmFilePath = FileUtil.toSystemIndependentName(file.path)
            when (selected) {
                WasmEngine.WASMTIME -> wasmtimePath = runtime.path
                WasmEngine.WAMR -> wamrPath = runtime.path
                WasmEngine.NODE_JS -> nodePath = runtime.path
                WasmEngine.BROWSER -> chromePath = runtime.path
                else -> error("no fake for $selected")
            }
            if (lldb != null) lldbPath = lldb
        }
    }

    protected fun environment(configuration: WasmRunConfiguration, runner: ProgramRunner<RunnerSettings>): ExecutionEnvironment {
        val settings = RunManager.getInstance(project).createConfiguration(configuration, configuration.factory!!)
        return ExecutionEnvironment(DefaultDebugExecutor.getDebugExecutorInstance(), runner, settings, project)
    }

    /** Clicks Debug: what the platform does with [runner], without the tool window. Throws what the runner throws. */
    protected fun debug(
        configuration: WasmRunConfiguration,
        runner: ProgramRunner<RunnerSettings> = when (configuration.engine) {
            WasmEngine.WASMTIME, WasmEngine.WAMR -> WasmDebugRunner()
            else -> CdpDebugRunner()
        },
    ) {
        val execute = runner.javaClass.getDeclaredMethod("doExecute", RunProfileState::class.java, ExecutionEnvironment::class.java)
        execute.isAccessible = true
        try {
            execute.invoke(runner, RunProfileState { _, _ -> null }, environment(configuration, runner))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /**
     * Clicks Cancel in the progress dialog of [start] as soon as [program] runs, and checks that the program ends within
     * 5 seconds, which is before any wait of the start could be over.
     */
    protected fun assertCancelEnds(program: FakeProgram, start: () -> Unit) {
        val isEnded = ApplicationManager.getApplication().executeOnPooledThread(Callable {
            check(waitUntil(30_000) { program.pid != null }) { "the program was not started" }
            val indicators = CoreProgressManager.getCurrentIndicators()
            check(indicators.isNotEmpty()) { "no progress to cancel" }
            indicators.forEach { it.cancel() }
            waitUntil(5_000) { !program.isAlive }
        })
        val failure = runCatching(start).exceptionOrNull()
        assertEquals("the program is dead 5 seconds after the cancel", true, PlatformTestUtil.waitForFuture(isEnded, 60_000))
        assertTrue("the cancel is passed on: $failure", failure is ProcessCanceledException)
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(20)
        }
        return true
    }

    /** Waits with events dispatched, as in the running IDE. */
    protected fun waitFor(what: String, seconds: Int = 20, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching(what, condition, seconds)

    /** Dispatches events for a second, for something that must not happen. */
    protected fun letEventsPass() {
        val end = System.nanoTime() + 1_000_000_000
        while (System.nanoTime() < end) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    /** Runs [action] on a background thread, as the progress dialog does, while events are dispatched. */
    protected fun <T> inBackground(action: () -> T): T {
        val future = ApplicationManager.getApplication().executeOnPooledThread(Callable { runCatching(action) })
        return checkNotNull(PlatformTestUtil.waitForFuture(future, 60_000)).getOrThrow()
    }

    private companion object {
        /** Contains the debug options of both runtimes. */
        const val HELP = "Usage: wasmtime run [OPTIONS] <WASM>...\n  -g, --gdbstub <[ADDR:]PORT>\n" +
            "  -g=ip:port  Set the debug sever address"
        const val ASKED = "lldb.asked-to-connect"
    }
}
