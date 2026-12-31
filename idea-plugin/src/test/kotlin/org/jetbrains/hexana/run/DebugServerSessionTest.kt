package org.jetbrains.hexana.run

import com.intellij.execution.process.NopProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import org.jetbrains.hexana.breakpoints.BinaryBreakpointRegistry
import org.jetbrains.hexana.breakpoints.BinaryIdentityProvider
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import org.jetbrains.hexana.shared.BinaryAnchor
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JPanel
import javax.swing.SwingUtilities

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
        WasmDebugFixtures.file("repro-loop").copyTo(File(sourceDirectory, "repro-loop.wasm"))
        File(WasmDebugFixtures.directory, "repro-loop.wat").copyTo(File(sourceDirectory, "src/repro-loop.wat"))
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
        s.waitFor("invalid 4")
        s.waitForConsoleLines(2)
        s.dispatchEvents()
        assertEquals("no breakpoint is shown as set, also not later", listOf("invalid 3", "paused", "invalid 4"), s.shown)
        assertEquals(2, s.consoleLines.size)
        assertTrue(s.consoleLines[0], s.consoleLines[0].startsWith("Breakpoint at loop.c:3 is not set. LLDB: "))
        assertEquals(noModuleFile(4), s.consoleLines[1])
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

    /** LLDB's id is not known at the removal. Nothing else happens afterwards, so the answer itself has to lead to the deletion. */
    fun testBreakpointRemovedDuringAPauseBeforeLldbAnswers_isDeletedAtOnce() = forEachSession { s ->
        s.start(s.lineBreakpoint(3))
        s.stopAt(STOP_AT_1, line = 3)
        s.waitFor("reached 3")
        s.addAndRemoveBeforeTheAnswer(4)
        s.releaseAnswer()

        s.waitUntil("the late breakpoint is deleted") { "breakpoint delete 2" in s.lldb.commands }
        s.dispatchEvents()
        assertEquals(listOf(set(3), set(4), "breakpoint delete 2"), s.lldb.breakpointCommands)
        assertEquals("still paused", 1, s.lldb.commands.count { it == "continue" })
        assertFalse("${s.shown}", "verified 4" in s.shown)
        assertFalse("LLDB's output thread must not send commands", ScriptedLldb.OUTPUT_THREAD in s.deletionThreads)
        assertFalse("not on the EDT", Thread.currentThread().name in s.deletionThreads)
    }

    /** WAMR takes the deletion while the program runs, and it may never stop. Wasmtime takes it only at the next stop. */
    fun testBreakpointRemovedBeforeLldbAnswersToARunningProgram_isDeleted() = forEachSession { s ->
        s.start(s.lineBreakpoint(3))
        s.stopAt(STOP_AT_1, line = 3)
        s.waitFor("reached 3")
        s.addAndRemoveBeforeTheAnswer(4)
        s.process.resume(null)
        eventually("the program is resumed") { s.lldb.commands.count { it == "continue" } == 2 }
        s.releaseAnswer()

        if (s.isWasmtime) {
            s.dispatchEvents()
            assertEquals("a change would end the running session", listOf(set(3), set(4)), s.lldb.breakpointCommands)
            s.stopAt(TRACE, line = 7)
        }
        s.waitUntil("the late breakpoint is deleted") { "breakpoint delete 2" in s.lldb.commands }
        s.dispatchEvents()
        assertEquals(listOf(set(3), set(4), "breakpoint delete 2"), s.lldb.breakpointCommands)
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

    /** LLDB resolves the breakpoint itself: the module file next to it changes nothing. */
    fun testBreakpointThatLldbResolves_getsNoAddressBreakpoint() = forEachSession(hasModule = true) { s ->
        s.start(s.lineBreakpoint(7))
        s.waitFor("verified 7")
        s.stopAt(STOP_AT_1, line = 7)
        s.waitFor("reached 7")
        assertEquals(listOf("verified 7", "reached 7"), s.shown)
        assertEquals(listOf(setInModule(7)), s.lldb.breakpointCommands)
        assertEmpty(s.consoleLines)
    }

    /** LLDB finds no code for the line, but the module has some. */
    fun testLineThatLldbCannotResolve_isSetByAddressBeforeTheStart() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(7))
        s.waitFor("verified 7")
        assertEquals(listOf("verified 7"), s.shown)
        assertEquals(
            listOf(setInModule(7), ADDRESS_OF_LINE_7, "breakpoint delete 1", "continue"),
            s.lldb.commands.filter { it.startsWith("breakpoint ") || it == "continue" },
        )
        assertTrue("the mark comes after the address breakpoint", ADDRESS_OF_LINE_7 in s.commandsAtFirstMark)
        assertEmpty(s.consoleLines)
    }

    /** `frame info` has no file in such a module. */
    fun testStopAtAnAddressBreakpointOfALine_isAStopAtThatLine() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(7))
        s.stopWithoutFile("* thread #1, stop reason = breakpoint 2.1", pc = 0x3d)
        s.waitFor("reached 7")
        assertEquals("repro-loop.wat:7", positionOf(s.topFrame()))
        s.dispatchEvents()
        assertEquals("not resumed", 1, s.lldb.commands.count { it == "continue" })
        assertEquals("shown once", 1, s.shown.count { it == "reached 7" })
        assertFalse("not a plain pause: ${s.shown}", "paused" in s.shown)
    }

    /** LLDB's `bt` has only the file name. It is found through a breakpoint in that file. */
    fun testFramesWithoutFile_getTheirPositionFromTheModule() = forEachSession(hasModule = true) { s ->
        s.start(s.lineBreakpoint(4))
        s.stopWithoutFile(TRACE, pc = 0x3d)
        s.waitFor("paused")
        val frames = s.frames()
        assertEquals(3, frames.size)
        assertEquals("LLDB knows the file of the last one", "repro-loop.wat:5", positionOf(frames[2]))
        assertEquals("tick:5", labelOf(frames[2]).joinToString("") { it.first })

        assertEquals("the top frame of the pause", "repro-loop.wat:7", positionOf(s.topFrame()))
        assertEquals("repro-loop.wat:7", positionOf(frames[0]))
        assertEquals("the call, not the return address", "repro-loop.wat:23", positionOf(frames[1]))
        assertEquals("tick:7, repro-loop.wat", labelOf(frames[0]).joinToString("") { it.first })
        assertEquals("start:23, repro-loop.wat", labelOf(frames[1]).joinToString("") { it.first })
        assertEquals(", repro-loop.wat" to SimpleTextAttributes.GRAYED_ATTRIBUTES, labelOf(frames[0]).last())
    }

    /** Line 2 declares the memory. */
    fun testLineWithoutCode_isShownAsNotSetWithOneConsoleLine() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(2))
        s.waitFor("invalid 2")
        s.waitForConsoleLines(1)
        repeat(3) { stop ->
            s.stopWithoutFile(TRACE, pc = 0x38)
            s.waitUntil("stop $stop is shown") { s.shown.count { it == "paused" } == stop + 1 }
            s.process.resume(null)
            eventually("the program is resumed") { s.lldb.commands.count { it == "continue" } == stop + 2 }
        }
        s.dispatchEvents()
        assertEquals(listOf("$NO_CODE_ON_LINE_2 $WAT_HINT"), s.consoleLines)
        assertEquals(listOf("the module has no code for this line. $WAT_HINT").map { "Not set: $it" }, s.invalidReasons.distinct())
        assertFalse("${s.shown}", "verified 2" in s.shown)
    }

    fun testLineThatLldbCannotResolve_withoutModuleFile_isShownAsNotSetWithoutHint() = forEachSession { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(3))
        s.waitFor("invalid 3")
        s.waitForConsoleLines(1)
        s.dispatchEvents()
        assertEquals(listOf("invalid 3"), s.shown)
        assertEquals(listOf(noModuleFile(3)), s.consoleLines)
    }

    /** LLDB reports a location for a breakpoint that was shown as not set. WAMR can be asked while the program runs. */
    fun testLocationThatLldbFindsLater_isShownAsSet() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(2))
        s.addLocation(1)
        if (s.isWasmtime) s.stopWithoutFile(TRACE, pc = 0x38)
        s.waitFor("verified 2")
        s.waitForConsoleLines(2)
        s.dispatchEvents()
        assertEquals(listOf("$NO_CODE_ON_LINE_2 $WAT_HINT", "Breakpoint at repro-loop.wat:2 is set now."), s.consoleLines)
    }

    /** Nothing said "not set" before, so nothing has to be corrected in the console. */
    fun testLocationThatLldbFindsAtOnce_isShownAsSetWithoutConsoleLine() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.isLocationAddedAfterAnswer = true
        s.start(s.lineBreakpoint(7))
        s.waitFor("verified 7")
        s.dispatchEvents()
        assertEquals(listOf("verified 7"), s.shown)
        assertEquals("LLDB's own location wins", listOf(setInModule(7)), s.lldb.breakpointCommands)
        assertEmpty(s.consoleLines)
    }

    fun testBreakpointsAddedWhileALaunchedProgramRuns_areExplainedOnce() = forEachSession(hasModule = true, isLaunched = true) { s ->
        checkMessageWhileRunning(s, WAITS_LAUNCHED)
    }

    /** Ending an attached session leaves the program running, so Wasmtime has to be restarted. */
    fun testBreakpointsAddedWhileAnAttachedProgramRuns_areExplainedOnce() = forEachSession(hasModule = true) { s ->
        checkMessageWhileRunning(s, WAITS_ATTACHED)
    }

    private fun checkMessageWhileRunning(s: Session, text: String) {
        s.start(s.lineBreakpoint(7))
        s.process.registerBreakpointInLldb(s.lineBreakpoint(4))
        s.process.registerBreakpointInLldb(s.lineBreakpoint(5))
        s.addWatBreakpoint(0x39)
        val expected = if (s.isWasmtime) listOf(text) else emptyList()
        s.waitUntil("the message is shown") { s.messages.size >= expected.size }
        s.waitForConsoleLines(expected.size)
        s.dispatchEvents()
        assertEquals(expected, s.messages)
        assertEquals(expected, s.consoleLines)
    }

    fun testWatBreakpointAddedWhileTheProgramRuns_isExplained() = forEachSession(hasModule = true) { s ->
        s.start()
        s.addWatBreakpoint(0x39)
        val expected = if (s.isWasmtime) listOf(WAITS_ATTACHED) else emptyList()
        s.waitUntil("the message is shown") { s.messages.size >= expected.size }
        s.dispatchEvents()
        assertEquals(expected, s.messages)
    }

    fun testBreakpointRemovedWhileTheProgramRuns_isNotExplained() = forEachSession(hasModule = true) { s ->
        val breakpoint = s.lineBreakpoint(7)
        s.start(breakpoint)
        s.process.unregisterBreakpointInLldb(breakpoint)
        s.dispatchEvents()
        assertEmpty(s.messages)
        assertEmpty(s.consoleLines)
    }

    /** The platform removes and adds a breakpoint again when something about it changes. The user has added nothing then. */
    fun testBreakpointChangedWhileTheProgramRuns_isNotExplained() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        val breakpoints = listOf(s.lineBreakpoint(7), s.lineBreakpoint(2))
        s.start(*breakpoints.toTypedArray())
        repeat(200) {
            for (breakpoint in breakpoints) {
                s.process.unregisterBreakpointInLldb(breakpoint)
                s.process.registerBreakpointInLldb(breakpoint)
            }
        }
        s.dispatchEvents()
        assertEmpty(s.messages)
    }

    /** The platform can have a valid breakpoint without a position for a moment. */
    fun testBreakpointWithoutPosition_isSentWithItsFileAndLine() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(7, hasPosition = false))
        assertEquals(setInModule(7), s.lldb.breakpointCommands.firstOrNull())
        s.waitFor("verified 7")
    }

    fun testStepOntoALineWithABreakpoint_isAStopAtTheBreakpoint() = forEachSession(hasModule = true) { s ->
        s.locations = 0
        s.start(s.lineBreakpoint(7))
        s.stopWithoutFile(TRACE, pc = 0x3d)
        s.waitFor("reached 7")
    }

    /**
     * A large module takes seconds. The process reports each use of the line table on the thread that makes it, and the
     * test itself runs on the EDT, like the calls of the platform.
     */
    fun testLineTableOfTheModule_isNeverReadOnTheEdt() = forEachSession(hasModule = true) { s ->
        assertTrue(SwingUtilities.isEventDispatchThread())
        s.locations = 0
        s.start(s.lineBreakpoint(7))
        s.waitFor("verified 7")
        assertTrue("searched at the start: ${s.lineTableUses}", s.lineTableUses.any { it.kind == LineTableUse.SEARCH })

        s.lineTableUses.clear()
        s.process.registerBreakpointInLldb(s.lineBreakpoint(9))
        s.stopWithoutFile("* thread #1, stop reason = breakpoint 2.1", pc = 0x3d)
        s.waitFor("reached 7")
        s.waitFor("verified 9")
        assertTrue("searched for the new line: ${s.lineTableUses}", s.lineTableUses.any { it.kind == LineTableUse.SEARCH })
        assertTrue("position of the stop: ${s.lineTableUses}", s.lineTableUses.any { it.kind == LineTableUse.POSITION })

        s.lineTableUses.clear()
        s.process.registerBreakpointInLldb(s.lineBreakpoint(5))
        s.waitFor("verified 5")
        val frames = s.frames()
        assertTrue("positions of the frames: ${s.lineTableUses}", s.lineTableUses.any { it.kind == LineTableUse.POSITION })
        // The platform asks the frames for these on the EDT.
        for (frame in frames + s.topFrame()) {
            positionOf(frame)
            labelOf(frame)
        }
        assertEmpty(s.usesOnEdt)
    }

    /** Checks all four kinds of sessions and reports every failure. */
    private fun forEachSession(hasModule: Boolean = false, isLaunched: Boolean = false, check: (Session) -> Unit) {
        val failures = ArrayList<AssertionError>()
        for (isWasmtime in listOf(true, false)) for (hasPython in listOf(true, false)) {
            val session = Session(isWasmtime, hasPython, hasModule, isLaunched)
            try {
                check(session)
            } catch (e: AssertionError) {
                failures += AssertionError("wasmtime=$isWasmtime python=$hasPython shown=${session.shown}: ${e.message}", e)
            } finally {
                session.close()
            }
        }
        if (failures.isEmpty()) return
        throw AssertionError("${failures.size} of 4 sessions:\n" + failures.joinToString("\n") { "${it.message}" }).apply {
            failures.forEach(::addSuppressed)
        }
    }

    private data class LineTableRecord(val kind: LineTableUse, val thread: String)

    /** With [hasModule], the source is `src/repro-loop.wat` next to its module. Without [isLaunched], the session is attached. */
    private inner class Session(val isWasmtime: Boolean, private val hasPython: Boolean, hasModule: Boolean, isLaunched: Boolean) {
        private val source = localFile(if (hasModule) "src/repro-loop.wat" else "loop.c")
        private val module = if (hasModule) localFile("repro-loop.wasm") else null
        val lldb = ScriptedLldb(hasPython)

        /** What the IDE shows, in order. */
        val shown = CopyOnWriteArrayList<String>()
        val messages = CopyOnWriteArrayList<String>()
        val markThreads = CopyOnWriteArrayList<String>()
        val invalidReasons = CopyOnWriteArrayList<String>()

        /** The threads that told LLDB to delete a breakpoint. */
        val deletionThreads = CopyOnWriteArrayList<String>()

        /** LLDB does not carry out this command, nor any later one, before the latch is open. */
        @Volatile
        private var heldCommand: Pair<String, CountDownLatch>? = null

        /** Every use of the module's line table, and those on the EDT. */
        val lineTableUses = CopyOnWriteArrayList<LineTableRecord>()
        val usesOnEdt = CopyOnWriteArrayList<LineTableRecord>()

        /** The lines that the process itself wrote to its console. */
        val consoleLines: List<String>
            get() = consoleText.toString().lines().filter { it.isNotBlank() }
        private val consoleText = StringBuffer()

        @Volatile
        var commandsAtFirstMark: List<String> = emptyList()

        /** What LLDB says about the next line breakpoint. An address breakpoint has one resolved location in a session with module. */
        @Volatile
        var locations = 1

        @Volatile
        var resolved = 1

        @Volatile
        var isLocationAddedAfterAnswer = false

        /** The description of the innermost frame, as in `frame info`. */
        @Volatile
        private var frame = frameWithFile(1)

        @Volatile
        private var suspendContext: XSuspendContext? = null

        @Volatile
        private var isStopped = false

        private val watBreakpoints = ArrayList<String>()
        private val lldbBreakpoints = PlainLldbBreakpoints(lldb)
        private val session = fake<XDebugSession> { name, arguments ->
            if (name.startsWith("setBreakpoint")) {
                markThreads += Thread.currentThread().name
                if (commandsAtFirstMark.isEmpty()) commandsAtFirstMark = lldb.commands
            }
            arguments.filterIsInstance<XSuspendContext>().firstOrNull()?.let { suspendContext = it }
            when (name) {
                "getProject" -> project
                "isStopped" -> isStopped
                "setBreakpointVerified" -> shown.add("verified ${lineOf(arguments[0])}")
                "setBreakpointInvalid" -> {
                    invalidReasons.add("${arguments[1]}")
                    shown.add("invalid ${lineOf(arguments[0])}")
                }
                "breakpointReached" -> shown.add("reached ${lineOf(arguments[0])}")
                "positionReached" -> shown.add("paused")
                "reportMessage" -> messages.add("${arguments[0]}")
                else -> null
            }
        }
        val process: WasmDebugProcess

        init {
            lldb.whenWritten = { if (it.startsWith("breakpoint delete ")) deletionThreads += Thread.currentThread().name }
            lldb.onQuestion = {
                waitIfHeld(it.argument)
                updateLldb()
                when (it.kind) {
                    "breakpoint" -> {
                        val new = lldbBreakpoints.add(it.argument)
                        lldb.answerBreakpoint(it, new.id, new.locations, new.resolved)
                        lldbBreakpoints.answered(new)
                    }
                    "resolved-breakpoints" -> lldb.answerStopCheck(it, *lldbBreakpoints.resolvedIds.toIntArray())
                    else -> lldb.answerStopCheck(it)
                }
            }
            lldb.onCommand = {
                waitIfHeld(it)
                updateLldb()
                lldbBreakpoints.run(it)
                if (it.startsWith("process connect")) lldb.stdout(TRACE)
                if (it == "frame info") lldb.stdout("frame #0: $frame")
                if (it == "bt") {
                    lldb.stdout("* thread #1, stop reason = trace")
                    lldb.stdout("  * frame #0: $frame")
                    lldb.stdout("    frame #1: 0x4000000000000065 wasm-0`start")
                    lldb.stdout("    frame #2: 0x4000000000000060 wasm-0`tick(n=0) at ${source.name}:5:3")
                }
            }
            val panel = JPanel()
            val console = fake<ConsoleView> { name, arguments ->
                if (name == "print" && arguments[1] == ConsoleViewContentType.SYSTEM_OUTPUT) consoleText.append(arguments[0])
                if (name == "getComponent") panel else null
            }
            val runtime = if (isLaunched) NopProcessHandler().apply { startNotify() } else null
            process = if (isWasmtime) {
                WasmtimeGdbDebugProcess(session, console, lldb.handler, runtime, lldb.communicator, "127.0.0.1", 4711, module?.path)
            } else {
                WamrDebugProcess(session, console, lldb.handler, runtime, lldb.communicator, "127.0.0.1", 4711, module?.path)
            }
            process.onLineTableUse = { kind ->
                val use = LineTableRecord(kind, Thread.currentThread().name)
                lineTableUses += use
                if (SwingUtilities.isEventDispatchThread()) usesOnEdt += use
            }
        }

        private fun updateLldb() {
            lldbBreakpoints.locations = locations
            // The resolved locations are some of the locations.
            lldbBreakpoints.resolved = if (locations == 0) 0 else resolved
            lldbBreakpoints.isLocationAddedAfterAnswer = isLocationAddedAfterAnswer
            if (module != null) {
                lldbBreakpoints.addressLocations = 1
                lldbBreakpoints.addressResolved = 1
            }
        }

        /** Without Python, the command also has a name for the breakpoint at its end. */
        private fun waitIfHeld(command: String) {
            val (held, isReleased) = heldCommand ?: return
            if (command.startsWith(held)) isReleased.await(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS)
        }

        /** LLDB has got the breakpoint, but answers only after [releaseAnswer]. */
        fun addAndRemoveBeforeTheAnswer(line: Int) {
            heldCommand = set(line) to CountDownLatch(1)
            val breakpoint = lineBreakpoint(line)
            process.registerBreakpointInLldb(breakpoint)
            waitUntil("LLDB is asked for line $line") { set(line) in lldb.commands }
            process.unregisterBreakpointInLldb(breakpoint)
        }

        fun releaseAnswer() {
            heldCommand?.second?.countDown()
        }

        private fun frameWithFile(line: Int) = "0x4000000000000060 wasm-0`tick(n=0) at ${source.path}:$line:3"

        /** Without [hasPosition], the breakpoint only knows its file and line. */
        fun lineBreakpoint(line: Int, hasPosition: Boolean = true): XLineBreakpoint<WasmBreakpointProperties> {
            val position = requireNotNull(XDebuggerUtil.getInstance().createPosition(source, line - 1))
            return fake { name, _ ->
                when (name) {
                    "getSourcePosition" -> position.takeIf { hasPosition }
                    "getFileUrl" -> source.url
                    "getLine" -> line - 1
                    else -> null
                }
            }
        }

        fun addWatBreakpoint(offset: Long) {
            val identity = requireNotNull(BinaryIdentityProvider.identityFor(module!!))
            val anchor = BinaryAnchor.Wasm(funcIdx = 0, byteOffset = offset, funcName = "tick", instrOrdinal = 1)
            watBreakpoints += BinaryBreakpointRegistry.getInstance(project).add(identity, anchor, module.path).id
        }

        fun addLocation(id: Int) = lldbBreakpoints.addLocation(id)

        fun topFrame(): XStackFrame = requireNotNull(suspendContext?.activeExecutionStack?.topFrame) { "no top frame" }

        fun frames(): List<XStackFrame> {
            val frames = CopyOnWriteArrayList<XStackFrame>()
            val container = fake<XExecutionStack.XStackFrameContainer> { name, arguments ->
                if (name == "addStackFrames") (arguments[0] as List<*>).forEach { frames += it as XStackFrame }
                null
            }
            suspendContext!!.activeExecutionStack!!.computeStackFrames(0, container)
            waitUntil("the frames are there") { frames.isNotEmpty() }
            return frames
        }

        fun start(vararg breakpoints: XLineBreakpoint<WasmBreakpointProperties>) {
            breakpoints.forEach(process::registerBreakpointInLldb)
            process.sessionInitialized()
            eventually("the program is started") { "continue" in lldb.commands }
        }

        fun stopAt(reason: String, line: Int) {
            frame = frameWithFile(line)
            lldb.stdout(reason)
        }

        /** As in a module whose lines LLDB cannot read. [pc] is an offset in the module. */
        fun stopWithoutFile(reason: String, pc: Int) {
            frame = "0x40000000${pc.toString(16).padStart(8, '0')} wasm-0`tick"
            lldb.stdout(reason)
        }

        fun waitFor(state: String) = waitUntil(state) { state in shown }

        /** A line is printed after its mark or message is shown, by another thread than this one. */
        fun waitForConsoleLines(count: Int) = waitUntil("$count console lines") { consoleLines.size >= count }

        fun waitUntil(what: String, condition: () -> Boolean) =
            PlatformTestUtil.waitWithEventsDispatching({ "$what, but: $shown ${lldb.commands}" }, condition, WAIT_SECONDS)

        /** For what must not happen: a wrong mark or message can come from a pooled thread, which nothing here waits for. */
        fun dispatchEvents(forMs: Long = 500) {
            val end = System.nanoTime() + forMs * 1_000_000
            while (System.nanoTime() < end) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(10)
            }
        }

        fun close() {
            isStopped = true
            releaseAnswer()
            watBreakpoints.forEach(BinaryBreakpointRegistry.getInstance(project)::remove)
            process.stop()
            lldb.close()
        }

        private fun lineOf(breakpoint: Any?): Int = with(breakpoint as XLineBreakpoint<*>) { sourcePosition?.line ?: line } + 1
    }

    private fun localFile(path: String): VirtualFile =
        requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(sourceDirectory, path)))

    /** `file:line`, 1-based, or `null` if the frame has no position. */
    private fun positionOf(frame: XStackFrame): String? = frame.sourcePosition?.let { "${it.file.name}:${it.line + 1}" }

    private fun labelOf(frame: XStackFrame): List<Pair<String, SimpleTextAttributes>> {
        val parts = ArrayList<Pair<String, SimpleTextAttributes>>()
        frame.customizePresentation(
            fake<ColoredTextContainer> { name, arguments ->
                if (name == "append") parts += arguments[0] as String to arguments[1] as SimpleTextAttributes
                null
            },
        )
        return parts
    }

    private companion object {
        val WAIT_SECONDS = TimeUnit.MILLISECONDS.toSeconds(ScriptedLldb.WAIT_MS).toInt()
        const val TRACE = "* thread #1, stop reason = trace"
        const val SIGTRAP = "* thread #1, stop reason = signal SIGTRAP"

        /** `i32.add` in repro-loop.wat, at offset 0x3d of the module. */
        const val ADDRESS_OF_LINE_7 = "breakpoint set --address 0x400000000000003d"

        const val WAT_HINT = "To stop in this module, set a breakpoint in WAT (virtualized)."
        const val NO_CODE_ON_LINE_2 = "Breakpoint at repro-loop.wat:2 is not set: the module has no code for this line."
        private const val WHEN_IT_STOPS_NEXT = "Breakpoints added while Wasmtime runs the program take effect when it stops next."
        const val WAITS_LAUNCHED = "$WHEN_IT_STOPS_NEXT To apply them now, restart the debug session."
        const val WAITS_ATTACHED = "$WHEN_IT_STOPS_NEXT To apply them now, restart Wasmtime and attach again."

        fun noModuleFile(line: Int) =
            "Breakpoint at loop.c:$line is not set: LLDB found no code for this line, and the module file was not found. " +
                "To let Hexana look it up, start the module from a run configuration."

        fun set(line: Int) = "breakpoint set --file \"loop.c\" --line $line"

        fun setInModule(line: Int) = "breakpoint set --file \"repro-loop.wat\" --line $line"
    }
}
