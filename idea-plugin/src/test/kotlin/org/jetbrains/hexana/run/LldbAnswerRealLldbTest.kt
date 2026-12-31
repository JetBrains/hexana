package org.jetbrains.hexana.run

import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.openapi.util.Key
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Asks a real LLDB the questions of [LldbCommunicator.ask]. No program is started.
 *
 * An LLDB without Python has to pass too: the wasi-sdk has such a build, and the plugin offers it for download. Skipped with
 * a reason if there is no LLDB. `HEXANA_TEST_LLDB` chooses the LLDB; then a missing file or a broken Python is a failure.
 */
class LldbAnswerRealLldbTest {

    private lateinit var process: Process
    private lateinit var communicator: LldbCommunicator
    private var hasPython = false

    @Before
    fun startLldb() {
        val required = System.getenv("HEXANA_TEST_LLDB")?.takeIf { it.isNotBlank() }
        val lldb = required ?: findLldb()
        if (required != null && !File(required).canExecute()) fail("HEXANA_TEST_LLDB is not an executable file: $required")
        skipUnless(lldb != null, "no LLDB found in ${lldbCandidates()}")

        process = ProcessBuilder(lldb, "--no-lldbinit", "--no-use-colors").start()
        val handler = OSProcessHandler(process, lldb, Charsets.UTF_8)
        communicator = LldbCommunicator(handler).apply { attachToProcessHandler() }
        val output = StringBuffer()
        handler.addProcessListener(object : ProcessAdapter() {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                output.append(event.text)
            }
        })
        handler.startNotify()

        hasPython = requireNotNull(communicator.hasPython(ANSWER_MS)) { "LLDB at $lldb does not answer" }
        println("[LldbAnswerRealLldbTest] runs with $lldb, Python: $hasPython")
        if (required != null && !hasPython) {
            eventually("LLDB at $lldb says that it was built without Python. Its output: $output") { WITHOUT_PYTHON in output }
        }
        communicator.sendCommand("target create \"$TARGET\"")
    }

    @After
    fun stopLldb() {
        if (!::process.isInitialized) return
        // Some builds ignore the signal of Process.destroy().
        communicator.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    @Test
    fun lineBreakpointWithoutAMatch_hasAnIdAndNoLocations() {
        val fileNames = listOf("nosuchfile.rs", "no such file.rs", "it's.rs", "a \\\"quoted\\\" name.rs", "größe.rs")
        val ids = fileNames.map { fileName ->
            val answer = ask(LldbQuestion.setBreakpoint("breakpoint set --file \"$fileName\" --line 3"))
            assertNull(fileName, answer.error)
            assertEquals(fileName, 0, answer.locations)
            assertEquals(fileName, 0, answer.resolvedLocations)
            assertNotNull(fileName, answer.breakpointId)
            answer.breakpointId
        }
        assertEquals("ids are distinct", fileNames.size, ids.toSet().size)
    }

    @Test
    fun wrongCommand_isAnError_withLldbsTextIfThereIsPython() {
        val answer = ask(LldbQuestion.setBreakpoint("nosuchcommand_hexana"))
        assertTrue("${answer.error}", answer.error.orEmpty().contains(if (hasPython) "nosuchcommand_hexana" else "did not confirm"))
        assertNull(answer.breakpointId)
    }

    @Test
    fun exceptionInTheCode_isAnError() {
        assertTrue(ask(LldbQuestion("nosuchkind", "")).error.orEmpty().isNotBlank())
        assertNotNull("the next question still works", ask(LldbQuestion.setBreakpoint(SET_BREAKPOINT)).breakpointId)
    }

    @Test
    fun twoQuestionsAtOnce_getTheirOwnAnswers() {
        val good = CompletableFuture.supplyAsync { ask(LldbQuestion.setBreakpoint(SET_BREAKPOINT)) }
        val bad = CompletableFuture.supplyAsync { ask(LldbQuestion.setBreakpoint("nosuchcommand_hexana")) }
        assertNotNull(good.get(ANSWER_MS, TimeUnit.MILLISECONDS).breakpointId)
        assertNull(good.get().error)
        assertNotNull(bad.get(ANSWER_MS, TimeUnit.MILLISECONDS).error)
    }

    /**
     * After connecting to Wasmtime the pc is 0x0 and has no valid line. An address breakpoint has no line either, and two
     * missing lines are not a match.
     */
    @Test
    fun firstStopChecks_matchNothingWithoutAValidPosition() {
        assertNotNull(ask(LldbQuestion.setBreakpoint("breakpoint set --address 0x400000000000005c")).breakpointId)
        assertNotNull(ask(LldbQuestion.setBreakpoint(SET_BREAKPOINT)).breakpointId)
        for (question in listOf(LldbQuestion.stoppedAtPc, LldbQuestion.stoppedAtLine)) {
            assertEquals(question.kind, emptyList<Int>(), ask(question).matchingBreakpointIds)
        }
    }

    /** LLDB knows the breakpoint but found no code for it, and nothing runs in which it could be set. */
    @Test
    fun breakpointWithoutLocation_isNotResolved() {
        assertNotNull(ask(LldbQuestion.setBreakpoint(SET_BREAKPOINT)).breakpointId)
        val answer = ask(LldbQuestion.resolvedBreakpoints)
        assertNull(answer.error)
        assertEquals(emptyList<Int>(), answer.matchingBreakpointIds)
    }

    @Test
    fun commandOutput_isComplete() {
        repeat(20) {
            val output = communicator.sendCommandAndCollectOutput("target list", ANSWER_MS)
            assertTrue("$output", output.any { TARGET in it })
            assertTrue("$output", output.none { "HEXANA" in it })
        }
    }

    private fun ask(question: LldbQuestion): LldbAnswer {
        val answer = communicator.ask(question, ANSWER_MS)
        return requireNotNull(answer) { "LLDB did not answer: ${question.kind} ${question.argument}" }
    }

    private fun skipUnless(condition: Boolean, reason: String) {
        if (!condition) println("[LldbAnswerRealLldbTest] SKIPPED: $reason")
        assumeTrue(reason, condition)
    }

    private fun findLldb(): String? = lldbCandidates().firstOrNull { File(it).canExecute() }

    private fun lldbCandidates(): List<String> =
        listOf("/opt/homebrew/opt/llvm/bin/lldb", "/usr/local/opt/llvm/bin/lldb") +
            System.getenv("PATH").orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() }.map { "$it/lldb" } +
            "/usr/bin/lldb"

    private companion object {
        const val WITHOUT_PYTHON = "built without scripting language support"
        const val TARGET = "/bin/ls"
        const val ANSWER_MS = 30_000L
        const val SET_BREAKPOINT = "breakpoint set --file \"nosuchfile.rs\" --line 3"
    }
}
