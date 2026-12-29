package org.jetbrains.hexana.run

import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JPanel

/**
 * The real debug processes of Wasmtime and WAMR with a scripted LLDB: from connecting to stops, with line breakpoints that
 * exist before the start or are added later. Each test runs with and without Python in LLDB.
 */
class DebugServerSessionTest : BasePlatformTestCase() {

    /** A stop is resolved in the local file system. */
    private lateinit var sourceDirectory: File

    override fun setUp() {
        super.setUp()
        sourceDirectory = FileUtil.createTempDirectory("debug-server-session", null).canonicalFile
        VfsRootAccess.allowRootAccess(testRootDisposable, sourceDirectory.path)
        File(sourceDirectory, "loop.c").writeText("\n".repeat(10))
    }

    fun testBreakpointIsSetBeforeTheStart_andPausesTheIde() = forEachSession { s ->
        s.start(s.lineBreakpoint(3))
        assertEquals(listOf(set(3), "continue"), s.lldb.commands.filter { it == set(3) || it == "continue" })
        s.waitFor("verified 3")

        s.stopAt(STOP_AT_1, line = 3)
        s.waitFor("reached 3")
        assertEmpty(s.messages)
        assertFalse("LLDB's output thread must not wait for the IDE", ScriptedLldb.OUTPUT_THREAD in s.markThreads)
    }

    /** One location that LLDB could set is enough to stop the program. */
    fun testLineWithSomeResolvedLocations_isShownAsSet() = forEachSession { s ->
        s.locations = 2
        s.resolved = 1
        s.start(s.lineBreakpoint(3))
        s.waitFor("verified 3")
        assertEquals(listOf("verified 3"), s.shown)
    }

    fun testRejectedAndPendingBreakpoints_areNotShownAsSet() = forEachSession { s ->
        s.resolved = 0
        s.start(s.lineBreakpoint(3))
        s.waitFor("invalid 3")
        s.stopAt(TRACE, line = 7)
        s.waitFor("paused")
        s.locations = 0
        s.process.registerBreakpointInLldb(s.lineBreakpoint(4))
        eventually("the second breakpoint is sent") { set(4) in s.lldb.commands }
        s.lldb.sync()
        assertEquals("a pending breakpoint gets no mark", listOf("invalid 3", "paused"), s.shown)
    }

    /** With WAMR it is set at once, with Wasmtime at the next stop, because a change would end the running session. */
    fun testBreakpointAddedWhileTheProgramRuns_reachesLldb() = forEachSession { s ->
        s.start(s.lineBreakpoint(3))
        s.process.registerBreakpointInLldb(s.lineBreakpoint(4))
        if (s.isWasmtime) {
            Thread.sleep(200)
            assertFalse(set(4) in s.lldb.commands)
            s.stopAt(STOP_AT_1, line = 3)
            s.waitFor("reached 3")
        }
        s.waitFor("verified 4")
        assertEquals("sent once", 1, s.lldb.commands.count { it == set(4) })
        assertEquals("the first one stays", 1, s.lldb.commands.count { it == set(3) })
    }

    fun testBreakpointAddedDuringAPause_reachesLldb() = forEachSession { s ->
        s.start(s.lineBreakpoint(3))
        s.stopAt(STOP_AT_1, line = 3)
        s.waitFor("reached 3")
        s.process.registerBreakpointInLldb(s.lineBreakpoint(4))
        s.waitFor("verified 4")
    }

    fun testStopAtARemovedBreakpoint_resumes() = forEachSession { s ->
        val breakpoint = s.lineBreakpoint(3)
        s.start(breakpoint)
        s.waitFor("verified 3")
        s.process.unregisterBreakpointInLldb(breakpoint)
        s.stopAt(STOP_AT_1, line = 3)
        eventually("the program is resumed") { s.lldb.commands.count { it == "continue" } == 2 }
        assertEquals("deleted once, by its id", listOf(set(3), "breakpoint delete 1"), s.lldb.breakpointCommands)
        assertEquals("not paused", listOf("verified 3"), s.shown)
    }

    /** WAMR reports the interrupt for a change as a stop of its own. */
    fun testStopOfAChange_doesNotPauseWamr() = forEachSession { s ->
        if (s.isWasmtime) return@forEachSession
        val breakpoint = s.lineBreakpoint(3)
        s.start(breakpoint)
        s.waitFor("verified 3")
        s.process.unregisterBreakpointInLldb(breakpoint)
        s.stopAt(SIGTRAP, line = 7)
        eventually("the program is resumed") { s.lldb.commands.count { it == "continue" } == 2 }
        assertEquals(listOf("verified 3"), s.shown)

        s.stopAt(SIGTRAP, line = 7)
        s.waitFor("paused")
    }

    private fun forEachSession(check: (Session) -> Unit) {
        for (isWasmtime in listOf(true, false)) for (hasPython in listOf(true, false)) {
            val session = Session(isWasmtime, hasPython)
            try {
                check(session)
            } catch (e: AssertionError) {
                throw AssertionError("wasmtime=$isWasmtime python=$hasPython shown=${session.shown}: ${e.message}", e)
            } finally {
                session.close()
            }
        }
    }

    private inner class Session(val isWasmtime: Boolean, hasPython: Boolean) {
        private val source =
            requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(sourceDirectory, "loop.c")))
        val lldb = ScriptedLldb(hasPython)

        /** What the IDE shows, in order. */
        val shown = CopyOnWriteArrayList<String>()
        val messages = CopyOnWriteArrayList<String>()
        val markThreads = CopyOnWriteArrayList<String>()

        /** What LLDB says about the next breakpoint. */
        @Volatile
        var locations = 1

        @Volatile
        var resolved = 1

        private var nextId = 1

        @Volatile
        private var line = 1

        @Volatile
        private var isStopped = false

        private val plain = PlainLldbBreakpoints(lldb)
        private val session = fake<XDebugSession> { name, arguments ->
            if (name.startsWith("setBreakpoint")) markThreads += Thread.currentThread().name
            when (name) {
                "getProject" -> project
                "isStopped" -> isStopped
                "setBreakpointVerified" -> shown.add("verified ${lineOf(arguments[0])}")
                "setBreakpointInvalid" -> shown.add("invalid ${lineOf(arguments[0])}")
                "breakpointReached" -> shown.add("reached ${lineOf(arguments[0])}")
                "positionReached" -> shown.add("paused")
                "reportMessage" -> messages.add("${arguments[0]}")
                else -> null
            }
        }
        val process: WasmDebugProcess

        init {
            lldb.onQuestion = {
                if (it.kind == "breakpoint") lldb.answerBreakpoint(it, nextId++, locations, resolved) else lldb.answerStopCheck(it)
            }
            lldb.onCommand = {
                plain.locations = locations
                plain.resolved = resolved
                plain.run(it)
                if (it.startsWith("process connect")) lldb.stdout(TRACE)
                if (it == "frame info") lldb.stdout("frame #0: 0x4000000000000060 wasm-0`tick(n=0) at ${source.path}:$line:3")
            }
            val panel = JPanel()
            val console = fake<ExecutionConsole> { name, _ -> if (name == "getComponent") panel else null }
            process = if (isWasmtime) {
                WasmtimeGdbDebugProcess(session, console, lldb.handler, null, lldb.communicator, "127.0.0.1", 4711, null)
            } else {
                WamrDebugProcess(session, console, lldb.handler, null, lldb.communicator, "127.0.0.1", 4711)
            }
        }

        fun lineBreakpoint(line: Int): XLineBreakpoint<WasmBreakpointProperties> {
            val position = requireNotNull(XDebuggerUtil.getInstance().createPosition(source, line - 1))
            return fake { name, _ -> if (name == "getSourcePosition") position else null }
        }

        fun start(vararg breakpoints: XLineBreakpoint<WasmBreakpointProperties>) {
            breakpoints.forEach(process::registerBreakpointInLldb)
            process.sessionInitialized()
            eventually("the program is started", ScriptedLldb.WAIT_MS) { "continue" in lldb.commands }
        }

        fun stopAt(reason: String, line: Int) {
            this.line = line
            lldb.stdout(reason)
        }

        fun waitFor(state: String) =
            PlatformTestUtil.waitWithEventsDispatching({ "$state, but: $shown ${lldb.commands}" }, { state in shown }, 10)

        fun close() {
            isStopped = true
            process.stop()
            lldb.close()
        }

        private fun lineOf(breakpoint: Any?): Int = (breakpoint as XLineBreakpoint<*>).sourcePosition!!.line + 1
    }

    private companion object {
        const val TRACE = "* thread #1, stop reason = trace"
        const val SIGTRAP = "* thread #1, stop reason = signal SIGTRAP"

        fun set(line: Int) = "breakpoint set --file \"loop.c\" --line $line"

        /** An instance of the interface [T] whose methods return what [answer] says, or a default. */
        inline fun <reified T : Any> fake(crossinline answer: (name: String, arguments: Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, arguments ->
                when (method.name) {
                    "equals" -> self === arguments[0]
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "fake ${T::class.java.simpleName}"
                    else -> {
                        val result = answer(method.name, arguments ?: emptyArray())
                        when {
                            method.returnType == Void.TYPE -> null
                            result == null && method.returnType == Boolean::class.javaPrimitiveType -> false
                            else -> result
                        }
                    }
                }
            } as T
    }
}
