package org.jetbrains.hexana.run

import com.intellij.execution.process.ProcessOutputType
import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.ScriptedLldb.Companion.breakpointAnswer
import org.jetbrains.hexana.run.ScriptedLldb.Companion.tagged
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Only the line tagged with a question's id answers it. The listener also gets leftovers of earlier commands and the
 * whole output of the Wasmtime process, so neither the text nor the order of other lines may count.
 */
class LldbCommunicatorAnswerTest : UsefulTestCase() {

    private val foreignOutput = listOf(
        // Left over from connecting.
        "error: memory read failed for 0x0",
        // Printed by the program.
        "error: x",
        "warning: failed to set breakpoint site at 0x4000000000000037 for breakpoint 1.1: error sending the breakpoint request",
        "Breakpoint 9: where = x",
        // Printed by a Wasmtime that fails.
        """
        Process finished with exit code 137 (interrupted by signal 9:SIGKILL)
        Error: error while executing at wasm backtrace:
            0:  0x6a516 - wasmtime_internal_gdbstub_component.wasm!abort
            1:  0x58c52 - wasmtime_internal_gdbstub_component.wasm!std::sys::pal::wasi::helpers::abort_internal::h63e54149cdc40436
        Caused by:
            wasm trap: wasm `unreachable` instruction executed
        Process finished with exit code 1
        """.trimIndent(),
    )

    private val streams = listOf(ProcessOutputType.STDOUT, ProcessOutputType.STDERR)

    private lateinit var lldb: ScriptedLldb
    private val communicator get() = lldb.communicator

    override fun setUp() {
        super.setUp()
        lldb = ScriptedLldb()
    }

    override fun tearDown() {
        try {
            lldb.close()
        } finally {
            super.tearDown()
        }
    }

    // ---- Foreign lines ----

    fun testForeignLinesAroundTheAnswer_doNotChangeTheOutcome() {
        for (foreign in foreignOutput) for (stream in streams) for (before in listOf(true, false)) {
            ScriptedLldb().use { lldb ->
                lldb.onQuestion = { question ->
                    if (before) lldb.print(foreign, stream)
                    lldb.answerBreakpoint(question, id = 7)
                    if (!before) lldb.print(foreign, stream)
                }
                val outcome = lldb.communicator.sendAddressBreakpointChecked(ADDRESS)
                val case = "$stream, ${if (before) "before" else "after"} the answer: $foreign"
                assertEquals(case, AddressBreakpointOutcome(7, resolved = true, error = null), outcome)
                assertFalse(case, lldb.communicator.hasTimedOutQuestion)
            }
        }
    }

    fun testForeignLinesAlone_leaveTheQuestionUnanswered() {
        lldb.onQuestion = { for (foreign in foreignOutput) for (stream in streams) lldb.print(foreign, stream) }
        assertFalse(communicator.hasTimedOutQuestion)
        val outcome = communicator.sendAddressBreakpointChecked(ADDRESS, timeoutMs = SHORT_MS)
        assertEquals(AddressBreakpointOutcome(null, resolved = false, error = "LLDB did not answer in time"), outcome)
        assertTrue(communicator.hasTimedOutQuestion)
    }

    fun testEchoOfTheQuestion_isNoAnswer() {
        lldb.onQuestion = { lldb.stdout("(lldb) ${it.line}") }
        assertNull(askForBreakpoint(SHORT_MS))
        assertSize(1, lldb.questions)
    }

    // ---- Late answers ----

    fun testLateAnswers_goToTheirOwnQuestion_inEitherOrder() {
        for (firstQuestionFirst in listOf(true, false)) ScriptedLldb().use { lldb ->
            val lateAnswers = CopyOnWriteArrayList<LldbAnswer>()
            assertNull(lldb.communicator.ask(SET_BREAKPOINT, SHORT_MS) { lateAnswers += it })
            val second = CompletableFuture.supplyAsync { lldb.communicator.ask(SET_BREAKPOINT, ScriptedLldb.WAIT_MS) }
            eventually("both questions are written") { lldb.questions.size == 2 || second.isDone }

            val answers = listOf({ lldb.answerBreakpoint(lldb.questions[0], id = 1) }, { lldb.answerBreakpoint(lldb.questions[1], id = 2) })
            (if (firstQuestionFirst) answers else answers.reversed()).forEach { it() }

            assertEquals(2, second.get(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS)?.breakpointId)
            eventually("the late answer arrives") { lateAnswers.isNotEmpty() }
            assertEquals(listOf<Int?>(1), lateAnswers.map { it.breakpointId })
            assertTrue("a late answer does not undo the timeout", lldb.communicator.hasTimedOutQuestion)
        }
    }

    fun testQuestionThatIsNeverAnswered_doesNotAffectTheNext() {
        assertNull(askForBreakpoint(SHORT_MS))
        lldb.onQuestion = { lldb.answerBreakpoint(it, id = 2) }
        assertEquals(2, askForBreakpoint()?.breakpointId)
    }

    // ---- Damaged answers ----

    fun testDamagedAnswer_isIgnored() {
        val damaged = mapOf<String, (ScriptedLldb.Question) -> String>(
            "cut JSON" to { tagged(it.id, """{"id": 7, "locations": 1, "reso""") },
            "no JSON" to { tagged(it.id, "") },
            "no end tag" to { breakpointAnswer(it.id, 7).removeSuffix("__HEXANA_ANSWER_END__") },
            "unknown id" to { breakpointAnswer("00000000-0000-0000-0000-000000000000", 7) },
        )
        for ((case, line) in damaged) ScriptedLldb().use { lldb ->
            lldb.onQuestion = { lldb.stdout(line(it)) }
            assertNull(case, lldb.communicator.ask(SET_BREAKPOINT, SHORT_MS))
            assertTrue(case, lldb.communicator.hasTimedOutQuestion)
        }
    }

    fun testAnswerForAnUnknownId_doesNotHideTheRealOne() {
        lldb.onQuestion = {
            lldb.stdout(breakpointAnswer("00000000-0000-0000-0000-000000000000", 9))
            lldb.answerBreakpoint(it, id = 7)
        }
        assertEquals(7, askForBreakpoint()?.breakpointId)
    }

    fun testTagInTheMiddleOfALine_isFound() {
        lldb.onQuestion = { lldb.stdout("tick 12" + breakpointAnswer(it.id, 7) + "tick 13") }
        assertEquals(7, askForBreakpoint()?.breakpointId)
    }

    // ---- onAnswer ----

    fun testOnAnswer_runsOnce_andBeforeAStopThatFollows() {
        val answers = CopyOnWriteArrayList<LldbAnswer>()
        val stopCameFirst = AtomicBoolean()
        lldb.onQuestion = {
            val line = breakpointAnswer(it.id, 1)
            lldb.stdout("$line\n$line\n${ScriptedLldb.STOP_AT_1}")
        }
        communicator.ask(SET_BREAKPOINT, ScriptedLldb.WAIT_MS) {
            if (communicator.waitForStopEvent(0) != null) stopCameFirst.set(true)
            answers += it
        }
        val stop = communicator.waitForStopEvent(ScriptedLldb.WAIT_MS)

        assertEquals("1.1", (stop as? LldbCommunicator.StopEvent.BreakpointHit)?.breakpointId)
        assertFalse(stopCameFirst.get())
        assertEquals(listOf<Int?>(1), answers.map { it.breakpointId })
    }

    fun testOnAnswer_isDoneBeforeTheCallerWakes() {
        val done = AtomicBoolean()
        lldb.onQuestion = { lldb.answerBreakpoint(it, id = 1) }
        assertNotNull(communicator.ask(SET_BREAKPOINT, ScriptedLldb.WAIT_MS) {
            Thread.sleep(100)
            done.set(true)
        })
        assertTrue(done.get())
    }

    // ---- An answer is not shown to anybody else ----

    fun testLateAnswer_doesNotShowUpInCollectedOutput() {
        val lateAnswers = CopyOnWriteArrayList<LldbAnswer>()
        assertNull(communicator.ask(SET_BREAKPOINT, SHORT_MS) { lateAnswers += it })
        val frame = "frame #0: 0x400000000000005c wasm-0`spin"
        lldb.onCommand = {
            if (it == "frame info") {
                lldb.answerBreakpoint(lldb.questions[0], id = 1)
                lldb.stdout(frame)
            }
        }

        assertEquals(listOf(frame), communicator.sendCommandAndCollectOutput("frame info").filter { it.isNotBlank() })
        assertEquals(listOf<Int?>(1), lateAnswers.map { it.breakpointId })
    }

    fun testTextInsideAnAnswer_isNoStop() {
        val json = """{"output": "${ScriptedLldb.STOP_AT_1}", "id": 1, "locations": 0, "resolved": 0}"""
        lldb.onQuestion = { lldb.stdout(tagged(it.id, json)) }
        assertEquals(1, askForBreakpoint()?.breakpointId)
        lldb.sync()
        assertNull(communicator.waitForStopEvent(0))
    }

    // ---- What is written ----

    fun testQuestionCode_isInstalledOnce_beforeTheFirstQuestion() {
        lldb.onQuestion = { lldb.answerBreakpoint(it, id = 1) }
        askForBreakpoint()
        askForBreakpoint()
        val kinds = lldb.written.filter { "__HEXANA_PYTHON__" !in it.line }
            .map { if (it.line.startsWith(ScriptedLldb.INSTALL_PREFIX)) "install" else "question" }
        assertEquals(listOf("install", "question", "question"), kinds)
        assertSize(2, lldb.questions.map { it.id }.toSet())
    }

    fun testArgument_canHoldAnyFileName() {
        val command = "breakpoint set --file \"it's a \\\"file\\\" ü.rs\" --line 3"
        lldb.onQuestion = { lldb.answerBreakpoint(it, id = 1) }
        communicator.ask(LldbQuestion.setBreakpoint(command), ScriptedLldb.WAIT_MS)
        assertEquals(listOf(command), lldb.questions.map { it.argument })
    }

    fun testStopChecks_returnTheMatchingIds() {
        lldb.onQuestion = { if (it.kind == "stopped-at-pc") lldb.answerStopCheck(it, 2, 5) else lldb.answerStopCheck(it) }
        assertEquals(listOf(2, 5), communicator.ask(LldbQuestion.stoppedAtPc, ScriptedLldb.WAIT_MS)?.matchingBreakpointIds)
        assertEquals(emptyList<Int>(), communicator.ask(LldbQuestion.stoppedAtLine, ScriptedLldb.WAIT_MS)?.matchingBreakpointIds)
    }

    /** After the start's limit has passed, breakpoints are still written, but nobody waits for them. */
    fun testWithoutTimeLeft_theQuestionIsWritten_andItsAnswerStillArrives() {
        val lateAnswers = CopyOnWriteArrayList<LldbAnswer>()
        assertEquals(true, communicator.hasPython(ScriptedLldb.WAIT_MS))
        assertNull(communicator.ask(SET_BREAKPOINT, 0) { lateAnswers += it })
        assertEquals(listOf(SET_BREAKPOINT.argument), lldb.breakpointCommands)
        lldb.answerBreakpoint(lldb.questions.single(), id = 1)
        eventually("the late answer arrives") { lateAnswers.isNotEmpty() }
    }

    private fun askForBreakpoint(timeoutMs: Long = ScriptedLldb.WAIT_MS) = communicator.ask(SET_BREAKPOINT, timeoutMs)

    private companion object {
        const val ADDRESS = 0x400000000000005CuL
        const val SHORT_MS = 200L
        val SET_BREAKPOINT = LldbQuestion.setBreakpoint("breakpoint set --address 0x400000000000005c")
    }
}
