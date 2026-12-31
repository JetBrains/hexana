package org.jetbrains.hexana.debugger

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.Executor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerManagerListener
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import org.jetbrains.hexana.debugger.api.NativeDebugProvider
import org.jetbrains.hexana.debugger.api.NativeDebugTarget
import org.junit.Assume.assumeFalse
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.nio.file.Files
import java.nio.file.Path
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Icon

const val NATIVE_RUNNER_ID: String = "HexanaNativeDebugRunner"
const val LINE_TYPE_ID: String = "HexanaNativeLineBreakpoint"
const val CRASH_TYPE_ID: String = "HexanaNativeCrash"
const val ADAPTER_KEY: String = "hexana.native.debugger.lldbDap"

private const val PROVIDER_POINT = "org.jetbrains.hexana.nativeDebugProvider"
val PROVIDERS: ExtensionPointName<NativeDebugProvider> = ExtensionPointName(PROVIDER_POINT)

/** The run configuration of the language plugin. Counts how often its own state is executed. */
class FakeProfile(private val name: String = "demo", private val hasState: Boolean = true) : RunProfile {
    val stateRequested = AtomicInteger()
    val stateExecuted = AtomicInteger()

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? {
        stateRequested.incrementAndGet()
        if (!hasState) return null
        return RunProfileState { _, _ ->
            stateExecuted.incrementAndGet()
            null
        }
    }

    override fun getName(): String = name
    override fun getIcon(): Icon? = null
}

class OtherProfile : RunProfile {
    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? = null
    override fun getName(): String = "other"
    override fun getIcon(): Icon? = null
}

/** The language plugin: `.lang` files, breakpoints everywhere but in line 0. */
open class FakeProvider : NativeDebugProvider {
    val prepared = AtomicInteger()

    @Volatile
    var prepare: (ExecutionEnvironment) -> NativeDebugTarget = { error("nothing to debug was set") }

    /** The own breakpoint type of the plugin. Without one it uses Hexana's. */
    @Volatile
    var lineType: Class<out XLineBreakpointType<*>>? = null

    override fun isApplicable(profile: RunProfile): Boolean = profile is FakeProfile
    override fun canPutLineBreakpoint(file: VirtualFile, line: Int, project: Project): Boolean = file.extension == "lang" && line != 0
    override fun lineBreakpointType(): Class<out XLineBreakpointType<*>>? = lineType
    override fun prepareTarget(environment: ExecutionEnvironment): NativeDebugTarget {
        prepared.incrementAndGet()
        return prepare(environment)
    }
}

class OwnLineProperties : XBreakpointProperties<OwnLineProperties>() {
    override fun getState(): OwnLineProperties = this
    override fun loadState(state: OwnLineProperties) = Unit
}

/** A breakpoint type of the language plugin, in the same lines as [FakeProvider]. */
open class OwnLineType(id: String = "TestLangLine") : XLineBreakpointType<OwnLineProperties>(id, "Lang Line Breakpoints") {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean = file.extension == "lang" && line != 0
    override fun createBreakpointProperties(file: VirtualFile, line: Int): OwnLineProperties = OwnLineProperties()
}

class OwnLineSubtype : OwnLineType("TestLangLineSubtype")

/** What the platform said about one click on Debug. */
class Attempt(val environment: ExecutionEnvironment) {
    /** One entry for each "not started", with the cause. */
    val notStarted = CopyOnWriteArrayList<List<Throwable>>()
    val sessions = CopyOnWriteArrayList<XDebugSession>()

    /** The text that the platform shows, or `null` if the start ended without an error. */
    val error: String? get() = notStarted.single().singleOrNull()?.message
}

/**
 * Starts sessions as the Debug button does. A test with a session opens a project of its own and does not use the light
 * [project], so breakpoints and sessions do not reach other tests.
 */
@RunWith(JUnit4::class)
abstract class NativeDebugTestCase : BasePlatformTestCase() {
    protected val provider = FakeProvider()

    /** The real path of a new empty folder. */
    protected lateinit var folder: Path

    private val opened = mutableListOf<Project>()
    private val attempts = mutableListOf<Attempt>()

    override fun setUp() {
        super.setUp()
        folder = Files.createTempDirectory("native-debug").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, folder.toString())
        // Without it a background task runs on the caller's thread in tests, and nobody could cancel it.
        setSystemProperty("intellij.progress.task.ignoreHeadless", "true")
    }

    /** Until the end of the test. */
    protected fun setSystemProperty(name: String, value: String) {
        val before = System.setProperty(name, value)
        Disposer.register(testRootDisposable) { if (before == null) System.clearProperty(name) else System.setProperty(name, before) }
    }

    override fun tearDown() {
        try {
            attempts.flatMap { it.sessions }.forEach { it.stop() }
            waitUntil("sessions do not end") { attempts.all { attempt -> attempt.sessions.all { it.isStopped } } }
            releaseEditorsUntilQuiet()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            try {
                opened.forEach { PlatformTestUtil.forceCloseProjectWithoutSaving(it) }
                folder.toFile().deleteRecursively()
            } catch (e: Throwable) {
                addSuppressedException(e)
            } finally {
                super.tearDown()
            }
        }
    }

    /** The split debugger opens editors in a coroutine, sometimes after the session ended. See AttachedDebugSessionStartTest. */
    private fun releaseEditorsUntilQuiet() {
        val factory = EditorFactory.getInstance()
        val deadline = System.currentTimeMillis() + 15_000
        var quietSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline && System.currentTimeMillis() - quietSince < 1_000) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            if (factory.allEditors.isNotEmpty()) {
                factory.allEditors.forEach(factory::releaseEditor)
                quietSince = System.currentTimeMillis()
            }
            Thread.sleep(20)
        }
    }

    protected fun assumeSupportedSystem() = assumeFalse("Native debugging is not offered on Windows", SystemInfo.isWindows)

    protected fun registerProvider(provider: NativeDebugProvider = this.provider) {
        assertTrue("Hexana has no extension point $PROVIDER_POINT", PROVIDERS.getPointIfRegistered() != null)
        PROVIDERS.point.registerExtension(provider, testRootDisposable)
    }

    private fun ExtensionPointName<NativeDebugProvider>.getPointIfRegistered(): Any? =
        com.intellij.openapi.application.ApplicationManager.getApplication().extensionArea.getExtensionPointIfRegistered<Any>(name)

    protected fun openProject(path: Path = folder): Project {
        val project = ProjectManagerEx.getInstanceEx().openProject(path, OpenProjectTask.build()) ?: error("no project at $path")
        opened += project
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        return project
    }

    protected fun closeProject(project: Project) {
        opened -= project
        PlatformTestUtil.forceCloseProjectWithoutSaving(project)
    }

    protected fun useAdapter(path: Path) {
        Registry.get(ADAPTER_KEY).setValue(path.toString(), testRootDisposable)
    }

    protected fun writeExecutable(name: String, text: String = "#!/bin/sh\nexit 0\n"): Path {
        val file = Files.writeString(folder.resolve(name), text)
        file.toFile().setExecutable(true)
        return file
    }

    protected fun writeSource(name: String = "main.lang", text: String = "one\ntwo\nthree\nfour\n"): Path =
        Files.writeString(folder.resolve(name), text)

    protected fun virtualFile(path: Path): VirtualFile =
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: error("no virtual file for $path")

    // Runner

    protected fun runnerId(executorId: String, profile: RunProfile): String? = ProgramRunner.getRunner(executorId, profile)?.runnerId

    /** Clicks on Debug. Does not wait. [beforeStart] runs when the runner is chosen, but not yet started. */
    protected fun debug(project: Project, profile: RunProfile = FakeProfile(), beforeStart: () -> Unit = {}): Attempt {
        val environment = ExecutionEnvironmentBuilder.create(project, DefaultDebugExecutor.getDebugExecutorInstance(), profile).build()
        assertEquals(NATIVE_RUNNER_ID, environment.runner.runnerId)
        val attempt = Attempt(environment)
        attempts += attempt
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processNotStarted(executorId: String, env: ExecutionEnvironment, cause: Throwable?) {
                if (env === environment) attempt.notStarted += listOfNotNull(cause)
            }

            override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) = Unit
        })
        connection.subscribe(XDebuggerManager.TOPIC, object : XDebuggerManagerListener {
            override fun processStarted(debugProcess: XDebugProcess) {
                if (attempts.last() === attempt) attempt.sessions += debugProcess.session
            }
        })
        beforeStart()
        ExecutionManager.getInstance(project).restartRunProfile(environment)
        return attempt
    }

    /** Clicks on Debug and waits until the platform says that nothing started. No session may open. */
    protected fun debugWithoutSession(project: Project, profile: RunProfile = FakeProfile(), beforeStart: () -> Unit = {}): Attempt {
        // In tests the platform logs a run error that it would show to the user.
        val attempt = ignoringErrors {
            debug(project, profile, beforeStart).also {
                waitUntil("the start does not end") { it.notStarted.isNotEmpty() || it.sessions.isNotEmpty() }
            }
        }
        assertEquals("a session opened", 0, attempt.sessions.size + XDebuggerManager.getInstance(project).debugSessions.size)
        return attempt
    }

    protected fun debugWithSession(project: Project, profile: RunProfile = FakeProfile()): XDebugSession {
        val attempt = debug(project, profile)
        waitUntil("no session opens") { attempt.sessions.isNotEmpty() || attempt.notStarted.isNotEmpty() }
        assertEquals("the platform was told that nothing started", emptyList<Any>(), attempt.notStarted)
        return attempt.sessions.single()
    }

    /** Runs [action] and returns the messages of the logged errors and warnings instead of failing on them. */
    protected fun logged(action: () -> Unit): List<String> {
        val messages = CopyOnWriteArrayList<String>()
        LoggedErrorProcessor.executeWith<Throwable>(object : LoggedErrorProcessor() {
            override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<Action> {
                messages += "$message $t"
                return EnumSet.noneOf(Action::class.java)
            }

            override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
                messages += "$message $t"
                return false
            }
        }) { action() }
        return messages
    }

    protected fun <T : Any> ignoringErrors(action: () -> T): T {
        lateinit var result: T
        logged { result = action() }
        return result
    }

    // Breakpoints

    protected fun breakpointType(id: String): XBreakpointType<*, *>? =
        XBreakpointType.EXTENSION_POINT_NAME.extensionList.firstOrNull { it.id == id }

    @Suppress("UNCHECKED_CAST")
    protected fun lineType(): XLineBreakpointType<XBreakpointProperties<*>> =
        (breakpointType(LINE_TYPE_ID) ?: error("no breakpoint type $LINE_TYPE_ID")) as XLineBreakpointType<XBreakpointProperties<*>>

    protected fun <T : XLineBreakpointType<*>> registerLineType(type: T): T {
        XBreakpointType.EXTENSION_POINT_NAME.point.registerExtension(type, testRootDisposable)
        return type
    }

    protected fun addBreakpoint(
        project: Project,
        file: Path,
        line: Int,
        type: XLineBreakpointType<*> = lineType(),
        temporary: Boolean = false,
        configure: (XLineBreakpoint<*>) -> Unit = {},
    ): XLineBreakpoint<*> {
        val virtualFile = virtualFile(file)
        assertTrue("no breakpoint possible at ${file.fileName}:$line", type.canPutAt(virtualFile, line, project))
        // The properties come from the type itself, so they fit.
        @Suppress("UNCHECKED_CAST")
        val typed = type as XLineBreakpointType<XBreakpointProperties<*>>
        return WriteAction.compute<XLineBreakpoint<*>, Throwable> {
            XDebuggerManager.getInstance(project).breakpointManager
                .addLineBreakpoint(typed, virtualFile.url, line, typed.createBreakpointProperties(virtualFile, line), temporary)
                .also(configure)
        }
    }

    protected fun lineBreakpoints(project: Project): List<XLineBreakpoint<*>> =
        XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints.filterIsInstance<XLineBreakpoint<*>>()

    // Session

    protected fun waitUntil(message: String, seconds: Int = 30, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching(message, condition, seconds)

    protected fun waitForPause(session: XDebugSession) {
        waitUntil("the session does not stop at a breakpoint") { session.isPaused || session.isStopped }
        assertTrue("the session ended without a stop. Console: ${consoleText(session)}", session.isPaused)
    }

    protected fun waitForEnd(session: XDebugSession) {
        waitUntil("the session does not end") { session.isStopped || session.isPaused }
        assertTrue("the session stopped at ${session.currentPosition} instead of ending", session.isStopped)
    }

    /** The real exit status and the output are only here: the process handler of a DAP session reports 0 and no text. */
    protected fun consoleText(session: XDebugSession): String =
        (session.consoleView as? com.intellij.terminal.TerminalExecutionConsole)?.terminalWidget?.text.orEmpty()

    /** The console says once what crashed, in a line that starts with [reason]. */
    protected fun waitForReason(session: XDebugSession, reason: String) {
        fun count() = consoleText(session).lines().count { it.trim().startsWith(reason) }
        waitUntil("the console does not say $reason") { count() > 0 }
        assertEquals(consoleText(session), 1, count())
    }

    /** `file name:line` of each frame with source, from the top. Lines count from 0. */
    protected fun framesWithSource(session: XDebugSession): List<XStackFrame> {
        val frames = CopyOnWriteArrayList<XStackFrame>()
        var done = false
        var error: String? = null
        val stack = session.suspendContext?.activeExecutionStack ?: error("the session has no stack")
        stack.computeStackFrames(0, object : XExecutionStack.XStackFrameContainer {
            override fun addStackFrames(stackFrames: MutableList<out XStackFrame>, last: Boolean) {
                frames += stackFrames
                if (last) done = true
            }

            override fun errorOccurred(errorMessage: String) {
                error = errorMessage
                done = true
            }
        })
        waitUntil("no stack frames") { done }
        assertNull(error)
        return frames.filter { it.sourcePosition != null }
    }

    protected fun XStackFrame.place(): String = sourcePosition!!.let { "${it.file.path}:${it.line}" }

    protected fun program(path: Path, vararg arguments: String): GeneralCommandLine = GeneralCommandLine(path.toString(), *arguments)
}
