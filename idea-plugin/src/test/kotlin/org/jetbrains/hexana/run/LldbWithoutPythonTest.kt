package org.jetbrains.hexana.run

import com.intellij.execution.process.ProcessOutputType
import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An LLDB built without Python, such as the one of the wasi-sdk, refuses every `script` command. Breakpoints and command
 * output must work all the same, without waiting for an answer that cannot come.
 */
class LldbWithoutPythonTest : UsefulTestCase() {

    private lateinit var lldb: ScriptedLldb
    private lateinit var breakpoints: PlainLldbBreakpoints
    private val communicator get() = lldb.communicator

    override fun setUp() {
        super.setUp()
        lldb = ScriptedLldb(hasPython = false)
        breakpoints = PlainLldbBreakpoints(lldb)
        lldb.onCommand = breakpoints::run
    }

    override fun tearDown() {
        try {
            lldb.close()
        } finally {
            super.tearDown()
        }
    }

    // ---- Breakpoints ----

    fun testAddressBreakpoint_isConfirmed() {
        val answers = CopyOnWriteArrayList<AddressBreakpointOutcome>()
        val expected = AddressBreakpointOutcome(1, resolved = true, error = null)
        assertEquals(expected, communicator.sendAddressBreakpointChecked(ADDRESS, onlyWhenStopped = true) { answers += it })
        assertEquals(listOf(expected), answers)
        assertEquals(listOf(SET), lldb.commands)
        assertEmpty("the question code needs Python", lldb.questions)
        assertFalse(communicator.hasTimedOutQuestion)
    }

    fun testPendingBreakpoint_hasAnIdAndNoLocations() {
        breakpoints.locations = 0
        assertEquals(LldbAnswer(breakpointId = 1), ask(SET_LINE))
    }

    fun testLocationThatIsNotResolved_isAnErrorWithTheId() {
        breakpoints.resolved = 0
        val outcome = communicator.sendAddressBreakpointChecked(ADDRESS)
        assertEquals(1, outcome.breakpointId)
        assertFalse(outcome.resolved)
        assertNotNull(outcome.error)
    }

    fun testRejectedCommand_isAnErrorWithoutWaiting() {
        lldb.onCommand = { if (it.startsWith("breakpoint set")) lldb.stderr("error: invalid address") }
        val outcome = communicator.sendAddressBreakpointChecked(ADDRESS, timeoutMs = ScriptedLldb.WAIT_MS)
        assertEquals(AddressBreakpointOutcome(null, resolved = false, error = "LLDB did not confirm the breakpoint"), outcome)
        assertFalse(communicator.hasTimedOutQuestion)
    }

    fun testProgramOutput_neitherConfirmsNorRejects() {
        val foreign = listOf(
            "error: x",
            "Breakpoint 9: where = x",
            "Breakpoint 9: no locations (pending).",
            "warning: failed to set breakpoint site at 0x4000000000000037 for breakpoint 1.1",
        )
        for (text in foreign) for (stream in listOf(ProcessOutputType.STDOUT, ProcessOutputType.STDERR)) {
            ScriptedLldb(hasPython = false).use { lldb ->
                val breakpoints = PlainLldbBreakpoints(lldb)
                breakpoints.programOutput = { lldb.print(text, stream) }
                lldb.onCommand = breakpoints::run
                val expected = AddressBreakpointOutcome(1, resolved = true, error = null)
                assertEquals("$stream: $text", expected, lldb.communicator.sendAddressBreakpointChecked(ADDRESS))
            }
            ScriptedLldb(hasPython = false).use { lldb ->
                lldb.onCommand = { lldb.print("$text\n1: address = 0x5c, locations = 1, resolved = 1", stream) }
                assertNull("$stream: $text", lldb.communicator.sendAddressBreakpointChecked(ADDRESS).breakpointId)
            }
        }
    }

    fun testLateAnswer_goesToItsOwnQuestion() {
        assertEquals(false, communicator.hasPython(ScriptedLldb.WAIT_MS))
        var isFirst = true
        lldb.onCommand = {
            if (isFirst) Thread.sleep(400)
            isFirst = false
            breakpoints.run(it)
        }
        val late = CopyOnWriteArrayList<LldbAnswer>()
        assertNull(communicator.ask(LldbQuestion.setBreakpoint(SET), timeoutMs = 100) { late += it })
        assertTrue(communicator.hasTimedOutQuestion)
        assertEquals(2, ask(SET_LINE).breakpointId)
        assertEquals(listOf<Int?>(1), late.map { it.breakpointId })
    }

    /** WAMR stops for the change itself while LLDB answers. */
    fun testStopDuringAnAnswer_isNotLost() {
        communicator.resume()
        lldb.onCommand = {
            if (it.startsWith("breakpoint set")) lldb.stdout(SIGTRAP)
            breakpoints.run(it)
        }
        assertTrue(communicator.sendAddressBreakpointChecked(ADDRESS).resolved)
        assertEquals(LldbCommunicator.StopEvent.Stepped, communicator.waitForStopEvent(0))
        assertTrue(communicator.resumeAfterBreakpointChange())
    }

    fun testSilentLldb_stillGetsTheBreakpoint() {
        lldb.answersEndMarkers = false
        lldb.onCommand = {}
        assertNull(communicator.ask(LldbQuestion.setBreakpoint(SET), timeoutMs = 100))
        assertEquals("every LLDB understands these commands", listOf(SET), lldb.commands)
    }

    // ---- The first stop ----

    fun testFirstStop_byAddressAndByLine() {
        ask(SET)
        ask(SET_LINE)
        frame(pc = "0x400000000000005c")
        assertEquals(listOf(1), stoppedAt(LldbQuestion.stoppedAtPc))
        assertEquals(emptyList<Int>(), stoppedAt(LldbQuestion.stoppedAtLine))

        frame(pc = "0x4000000000000060", source = "/src/loop.c:3:2")
        assertEquals(emptyList<Int>(), stoppedAt(LldbQuestion.stoppedAtPc))
        assertEquals(listOf(2), stoppedAt(LldbQuestion.stoppedAtLine))

        frame(pc = "0x4000000000000060", source = "/other/loop.c:3")
        assertEquals("another directory", emptyList<Int>(), stoppedAt(LldbQuestion.stoppedAtLine))
    }

    fun testFirstStop_atAddressZeroWithoutALine_matchesNothing() {
        ask(SET)
        ask(SET_LINE)
        frame(pc = "0x00000000")
        assertEquals(emptyList<Int>(), stoppedAt(LldbQuestion.stoppedAtPc))
        assertEquals(emptyList<Int>(), stoppedAt(LldbQuestion.stoppedAtLine))
    }

    // ---- Other commands ----

    fun testCollectedOutput_endsWithoutWaiting() {
        lldb.onCommand = { if (it == "frame info") lldb.stdout("frame #0: 0x400000000000005c wasm-0`spin") }
        val start = System.nanoTime()
        repeat(3) {
            assertEquals(
                listOf("frame #0: 0x400000000000005c wasm-0`spin"),
                communicator.sendCommandAndCollectOutput("frame info", ScriptedLldb.WAIT_MS),
            )
        }
        assertTrue((System.nanoTime() - start) / 1_000_000 < ScriptedLldb.WAIT_MS)
    }

    fun testStopInCollectedOutput_isNoNewStop() {
        lldb.onCommand = { if (it == "bt") lldb.stdout(STOP_AT_1) }
        assertEquals(listOf(STOP_AT_1), communicator.sendCommandAndCollectOutput("bt"))
        assertNull(communicator.waitForStopEvent(0))
    }

    fun testScript_isNotSent() {
        assertEmpty(communicator.sendPythonScriptAndCollectOutput(listOf("print(1)"), ScriptedLldb.WAIT_MS))
        assertEmpty(lldb.commands)
    }

    private fun ask(command: String): LldbAnswer =
        requireNotNull(communicator.ask(LldbQuestion.setBreakpoint(command), ScriptedLldb.WAIT_MS)) { "no answer: $command" }

    private fun stoppedAt(question: LldbQuestion): List<Int>? = communicator.ask(question, ScriptedLldb.WAIT_MS)?.matchingBreakpointIds

    private fun frame(pc: String, source: String? = null) {
        lldb.onCommand = {
            when (it) {
                "frame info" -> lldb.stdout("frame #0: $pc wasm-0`tick + 1")
                "source info" -> if (source == null) {
                    lldb.stderr("error: no debug info for the selected frame")
                } else {
                    lldb.stdout("Lines found in module `wasm-0\n[0x400000000000005e-0x4000000000000065): $source")
                }
                else -> breakpoints.run(it)
            }
        }
    }

    private companion object {
        const val ADDRESS = 0x400000000000005CuL
        const val SET = "breakpoint set --address 0x400000000000005c"
        const val SET_LINE = "breakpoint set --file \"loop.c\" --line 3"
        const val SIGTRAP = "* thread #1, name = 'nobody', stop reason = signal SIGTRAP"
    }
}
