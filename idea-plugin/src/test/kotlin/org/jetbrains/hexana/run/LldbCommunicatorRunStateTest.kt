package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/** Wasmtime loses the connection if a breakpoint is changed while it runs, so no such command may follow `continue`. */
class LldbCommunicatorRunStateTest : UsefulTestCase() {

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

    fun testWhileRunning_changesOfAStoppedProgramAreNotSent() {
        val runCommands = mapOf<String, (LldbCommunicator) -> Unit>(
            "continue" to { it.resume() },
            "run" to { it.runProcess() },
            "next" to { it.stepOver() },
            "step" to { it.stepInto() },
            "finish" to { it.stepOut() },
            "thread step-inst" to { it.stepInstInto() },
            "thread step-inst-over" to { it.stepInstOver() },
        )
        for ((command, run) in runCommands) ScriptedLldb().use { lldb ->
            run(lldb.communicator)
            val outcome = lldb.communicator.sendAddressBreakpointChecked(ADDRESS, onlyWhenStopped = true, timeoutMs = 100)
            assertTrue(command, outcome.notSent)
            assertFalse(command, outcome.resolved)
            assertFalse(command, lldb.communicator.removeBreakpointById(1, onlyWhenStopped = true))
            assertEquals(listOf(command), lldb.commands)
            assertFalse("not sent is not a missing answer: $command", lldb.communicator.hasTimedOutQuestion)
        }
    }

    fun testWhileStopped_changesAreSent() {
        lldb.onQuestion = { lldb.answerBreakpoint(it, id = 1) }
        val outcome = communicator.sendAddressBreakpointChecked(ADDRESS, onlyWhenStopped = true)
        assertEquals(AddressBreakpointOutcome(1, resolved = true, error = null), outcome)
        assertTrue(communicator.removeBreakpointById(1, onlyWhenStopped = true))
        assertEquals(listOf(SET, "breakpoint delete 1"), lldb.commands)
    }

    /** WAMR sends changes at once, as before. */
    fun testWithoutTheFlag_changesAreSentWhileRunning() {
        communicator.resume()
        communicator.sendAddressBreakpointChecked(ADDRESS, timeoutMs = 0)
        assertTrue(communicator.removeBreakpointById(1))
        assertEquals(listOf("continue", SET, "breakpoint delete 1"), lldb.commands)
    }

    fun testConcurrentResume_noBreakpointCommandFollowsContinue() {
        repeat(200) { round ->
            ScriptedLldb().use { lldb ->
                val start = CyclicBarrier(3)
                val threads = listOf<(LldbCommunicator) -> Unit>(
                    { it.resume() },
                    { it.sendAddressBreakpointChecked(ADDRESS, onlyWhenStopped = true, timeoutMs = 0) },
                    { it.removeBreakpointById(1, onlyWhenStopped = true) },
                ).map { action ->
                    CompletableFuture.runAsync {
                        start.await(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS)
                        action(lldb.communicator)
                    }
                }
                threads.forEach { it.get(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS) }
                assertEquals("round $round: ${lldb.commands}", "continue", lldb.commands.last())
            }
        }
    }

    /** Two hits can be 2 ms apart, and a stop is handled while stops are suppressed. */
    fun testHitRightAfterResume_isNotDropped_evenInsideSuppression() {
        lldb.onCommand = { if (it == "continue") lldb.stdout(STOP_AT_1) }
        communicator.withStopEventsSuppressed {
            communicator.resume()
            lldb.sync()
        }
        val stop = communicator.waitForStopEvent(1_000)
        assertEquals("1.1", (stop as? LldbCommunicator.StopEvent.BreakpointHit)?.breakpointId)
        assertFalse(communicator.isRunning)
    }

    fun testDroppedStopLine_doesNotClearIsRunning() {
        communicator.resume()
        communicator.withStopEventsSuppressed {
            lldb.stdout(STOP_AT_1)
            lldb.sync()
        }
        assertNull("the line was dropped", communicator.waitForStopEvent(0))
        assertTrue(communicator.isRunning)
        assertTrue(communicator.sendAddressBreakpointChecked(ADDRESS, onlyWhenStopped = true, timeoutMs = 0).notSent)
    }

    fun testAcceptedStop_clearsIsRunning() {
        communicator.resume()
        lldb.stdout(STOP_AT_1)
        assertNotNull(communicator.waitForStopEvent(ScriptedLldb.WAIT_MS))
        assertFalse(communicator.isRunning)
    }

    fun testDestroy_nothingFollowsQuit() {
        repeat(200) { round ->
            ScriptedLldb().use { lldb ->
                val start = CyclicBarrier(2)
                val threads = listOf<(LldbCommunicator) -> Unit>(
                    { it.destroy() },
                    { communicator -> repeat(20) { communicator.sendCommand("frame info") } },
                ).map { action ->
                    CompletableFuture.runAsync {
                        start.await(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS)
                        action(lldb.communicator)
                    }
                }
                threads.forEach { it.get(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS) }
                val end = lldb.commands.dropWhile { it == "frame info" }
                assertEquals("round $round", listOf("process kill", "quit"), end)
            }
        }
    }

    /** The watchdog puts a stop it finds in `process status` into the queue, so that stop is accepted as well. */
    fun testStopFoundByTheWatchdog_clearsIsRunning() {
        communicator.resume()
        lldb.onCommand = { if (it == "process status") lldb.stdout(STOP_AT_1) }
        assertFalse(communicator.queryProcessExited())
        assertNotNull(communicator.waitForStopEvent(0))
        assertFalse(communicator.isRunning)
    }

    fun testStopEvent_carriesAllIds() {
        lldb.stdout("* thread #1, stop reason = breakpoint 1.1 2.1")
        val stop = communicator.waitForStopEvent(ScriptedLldb.WAIT_MS) as LldbCommunicator.StopEvent.BreakpointHit
        assertEquals(listOf("1.1", "2.1"), stop.breakpointIds)
        assertEquals("1.1", stop.breakpointId)
    }

    private companion object {
        const val ADDRESS = 0x400000000000005CuL
        const val SET = "breakpoint set --address 0x400000000000005c"
    }
}
