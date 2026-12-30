package org.jetbrains.hexana.run

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import org.jetbrains.hexana.wasisdk.WasiSdkStorage
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future

/**
 * Base of the tests about the choice of LLDB. Nothing depends on the computer: the wasi-sdk storage lies in a temporary
 * folder, and LLDB and the runtimes are shell scripts, so Windows is skipped.
 */
abstract class WasmLldbTestCase : BasePlatformTestCase() {

    protected lateinit var storage: WasiSdkStorage
    protected lateinit var defaultLldb: String

    private val notifications = CopyOnWriteArrayList<Notification>()
    private val originalLookup = WasmDebugRunner.defaultLldbLookup
    private val originalCommand = WasmDebugRunner.DEFAULT_LLDB_PATH

    protected val settings: WasmRuntimeSettings
        get() = WasmRuntimeSettings.getInstance()

    override fun shouldRunTest(): Boolean = !SystemInfo.isWindows && super.shouldRunTest()

    override fun setUp() {
        super.setUp()
        val os = if (SystemInfo.isMac) "macos" else "linux"
        storage = WasiSdkStorage(temporaryDirectory().toPath().resolve("wasi-sdk"), os, "arm64")
        ApplicationManager.getApplication().replaceService(WasiSdkStorage::class.java, storage, testRootDisposable)
        settings.loadState(WasmRuntimeSettingsState())
        defaultLldb = script("default-lldb", "exit 0")
        WasmDebugRunner.defaultLldbLookup = { defaultLldb }
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                notifications += notification
            }
        })
    }

    override fun tearDown() {
        try {
            WasmDebugRunner.defaultLldbLookup = originalLookup
            WasmDebugRunner.DEFAULT_LLDB_PATH = originalCommand
            settings.loadState(WasmRuntimeSettingsState())
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /** From now on this computer has no LLDB, also not on PATH. */
    protected fun removeDefaultLldb() {
        WasmDebugRunner.defaultLldbLookup = { null }
        WasmDebugRunner.DEFAULT_LLDB_PATH = "hexana-no-such-lldb"
    }

    protected fun temporaryDirectory(): File {
        val directory = Files.createTempDirectory("hexana-lldb").toFile()
        Disposer.register(testRootDisposable) { directory.deleteRecursively() }
        return directory
    }

    protected fun script(name: String, body: String): String = writeScript(File(temporaryDirectory(), name), body)

    /** Puts a wasi-sdk with a script as LLDB into the storage and returns the path of that LLDB. */
    protected fun installWasiSdk(version: Int, lldb: String = "exit 0"): String =
        writeScript(storage.installDir(version).resolve("bin/lldb").toFile(), lldb)

    /**
     * Puts a wasi-sdk into the storage whose LLDB is a link to the file of [COMMAND], so that the bare command stands for the
     * LLDB of that wasi-sdk.
     */
    protected fun installWasiSdkWithCommand(version: Int) {
        val lldb = File(installWasiSdk(version)).toPath()
        Files.delete(lldb)
        Files.createSymbolicLink(lldb, Path.of(commandFile))
    }

    /** The file that [COMMAND] stands for on PATH. */
    protected val commandFile: String
        get() = PathEnvironmentVariableUtil.findInPath(COMMAND)!!.absolutePath

    private fun writeScript(file: File, body: String): String {
        file.parentFile.mkdirs()
        file.writeText("#!/bin/sh\n$body\n")
        check(file.setExecutable(true))
        return file.path
    }

    /** A runtime with a debug server. It records its arguments; a launch ends at once. */
    protected fun runtime(engine: WasmEngine): String {
        val help = if (engine == WasmEngine.WAMR) IWASM_HELP else WASMTIME_HELP
        val directory = temporaryDirectory()
        val name = if (engine == WasmEngine.WAMR) "iwasm" else "wasmtime"
        return writeScript(File(directory, name), "echo \"$*\" >> \"$directory/$name.calls\"\ncat <<'EOF'\n$help\nEOF\nexit 0")
    }

    protected fun callsOf(runtime: String): List<String> = File("$runtime.calls").takeIf { it.exists() }?.readLines().orEmpty()

    /** The only call a runtime may get while LLDB does not start: the question for its options. */
    protected fun helpCallOf(engine: WasmEngine): String = if (engine == WasmEngine.WAMR) "--help" else "run --help"

    /** A configuration that debugs an empty core module. */
    protected fun configuration(engine: WasmEngine, runtime: String, lldb: String = ""): WasmRunConfiguration {
        val module = File(temporaryDirectory(), "empty.wasm")
        module.writeBytes(byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0))
        val factory = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
            .configurationFactories.first { it is WasmConfigurationFactory }
        val settings = RunManager.getInstance(project).createConfiguration(module.name, factory)
        return (settings.configuration as WasmRunConfiguration).apply {
            this.engine = engine
            wasmFilePath = module.path
            lldbPath = lldb
            if (engine == WasmEngine.WAMR) wamrPath = runtime else wasmtimePath = runtime
        }
    }

    /** The blocking part of a debug start, as the runner calls it. */
    protected fun prepare(configuration: WasmRunConfiguration) {
        val runner = WasmDebugRunner()
        if (configuration.engine == WasmEngine.WAMR) {
            runner.prepareWamrSession(configuration)
        } else {
            val settings = RunManager.getInstance(project).createConfiguration(configuration, configuration.factory!!)
            val executor = DefaultDebugExecutor.getDebugExecutorInstance()
            runner.prepareWasmtimeGdbSession(configuration, ExecutionEnvironment(executor, runner, settings, project))
        }
    }

    /**
     * Runs [task] on a pooled thread and returns what it threw, or null. The task has to catch it: the platform swallows a
     * ProcessCanceledException of a pooled task, and `get()` then returns null.
     */
    protected fun failureOnPooledThread(task: () -> Unit): Future<Throwable?> =
        ApplicationManager.getApplication().executeOnPooledThread(
            Callable<Throwable?> {
                try {
                    task()
                    null
                } catch (e: Throwable) {
                    e
                }
            },
        )

    /** Waits until the script of LLDB has written [started]. If [run] ends before that, fails with what it threw. */
    protected fun waitForLldb(started: File, run: Future<Throwable?>, seconds: Int) {
        PlatformTestUtil.waitWithEventsDispatching("LLDB was not started", { started.exists() || run.isDone }, seconds)
        if (!started.exists()) throw AssertionError("LLDB was not started before the task ended", run.get())
    }

    /** The notifications of the plugin so far. */
    protected fun shownNotifications(): List<Notification> {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        return notifications.filter { it.groupId == "hexana" }
    }

    protected fun shownTitles(): List<String> = shownNotifications().map { it.title }

    /** The lines about an LLDB at [path] that was killed, without the next step. */
    protected fun killedLines(path: String): List<String> = listOfNotNull(
        "LLDB does not start: $path",
        "Exit code 137: the process was killed (signal 9).",
        "macOS kills a program whose signature is broken. To check, run: codesign -v \"$path\"".takeIf { SystemInfo.isMac },
    )

    protected companion object {
        /** Stands for a bare `lldb`: on PATH of every computer with a shell, and ends with exit code 1. */
        const val COMMAND = "false"
        const val UNKNOWN_COMMAND = "hexana-no-such-lldb"
        const val KILLED = "kill -9 $$"
        const val PAGE = "Settings | Build, Execution, Deployment | WebAssembly"
        const val NO_LLDB = "No LLDB was found on this computer. Download a wasi-sdk or set an LLDB path in $PAGE."
        const val NOT_FOUND_TITLE = "LLDB Not Found for Wasm Debugging"

        private const val IWASM_HELP = "Usage: iwasm [-options] wasm_file [args...]\noptions:\n" +
            "  -g=ip:port               Set the debug sever address, default is debug disabled"
        private const val WASMTIME_HELP =
            "Runs a WebAssembly module\n\nUsage: wasmtime run [OPTIONS] <WASM>...\n\nOptions:\n  -g, --gdbstub <[ADDR:]PORT>"
    }
}
