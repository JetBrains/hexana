package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1

/**
 * WAMR answers the interrupt for a breakpoint change with `SIGTRAP`, and LLDB reports a stop without an id. Only that
 * stop is resumed. The user's own stops stay.
 */
class BreakpointChangeWhileRunningTest : UsefulTestCase() {

    private val changes = mapOf<String, (LldbCommunicator) -> Unit>(
        "add an address breakpoint" to { it.sendAddressBreakpointChecked(0x5CuL, timeoutMs = 0) },
        "add a line breakpoint" to {
            it.ask(LldbQuestion.setBreakpoint("breakpoint set --file \"a.c\" --line 1"), timeoutMs = 0)
        },
        "remove a breakpoint" to { it.removeBreakpointById(1) },
    )

    fun testStopOfAChange_isResumedOnce() = forEachChange { change, lldb, communicator ->
        communicator.resume()
        change(communicator)
        lldb.stopWith(SIGTRAP)
        assertTrue(communicator.resumeAfterBreakpointChange())
        assertTrue(communicator.isRunning)
        assertEquals("continue", lldb.commands.last())

        lldb.stopWith(SIGTRAP)
        assertFalse("the next stop has no change of its own", communicator.resumeAfterBreakpointChange())
    }

    /** WAMR can be so quick that its stop is read before the communicator writes the next line. */
    fun testStopReadWhileTheChangeIsWritten_isResumed() = forEachChange { change, lldb, communicator ->
        communicator.resume()
        lldb.whenWritten = {
            if (it.startsWith("breakpoint ")) {
                lldb.stdout(SIGTRAP)
                eventually("the stop is read") { !communicator.isRunning }
            }
        }
        change(communicator)
        assertNotNull(communicator.waitForStopEvent(ScriptedLldb.WAIT_MS))
        assertTrue(communicator.resumeAfterBreakpointChange())
    }

    fun testPause_winsOverAChange() = forEachChange { change, lldb, communicator ->
        communicator.resume()
        communicator.pause()
        change(communicator)
        lldb.stopWith(SIGTRAP)
        assertFalse("Pause before the change", communicator.resumeAfterBreakpointChange())

        communicator.resume()
        change(communicator)
        lldb.stopWith(SIGTRAP)
        communicator.pause()
        assertFalse("Pause while the stop is handled", communicator.resumeAfterBreakpointChange())
    }

    /** Resuming would turn the user's step into a run. */
    fun testStep_isNotTurnedIntoARun() = forEachChange { change, lldb, communicator ->
        communicator.stepOver()
        change(communicator)
        lldb.stopWith(SIGTRAP)
        assertFalse(communicator.resumeAfterBreakpointChange())
    }

    fun testOtherStopsAfterAChange_stay() = forEachChange { change, lldb, communicator ->
        for (reason in listOf(STOP_AT_1, "* thread #1, stop reason = trace", "* thread #1, stop reason = signal SIGSEGV")) {
            communicator.resume()
            change(communicator)
            lldb.stopWith(reason)
            assertFalse(reason, communicator.resumeAfterBreakpointChange())
        }
    }

    fun testChangeDuringAPause_doesNotHideTheNextStop() = forEachChange { change, lldb, communicator ->
        change(communicator)
        communicator.resume()
        lldb.stopWith(SIGTRAP)
        assertFalse(communicator.resumeAfterBreakpointChange())
    }

    /** A change may cause no stop, for example a breakpoint without a location. It must not hide a later stop. */
    fun testStopLongAfterAFinishedChange_stays() = forEachChange { change, lldb, communicator ->
        communicator.resume()
        change(communicator)
        lldb.sync()
        Thread.sleep(2_100)
        lldb.stopWith(SIGTRAP)
        assertFalse(communicator.resumeAfterBreakpointChange())
    }

    /** WAMR stops only when a host function such as a sleep returns, and LLDB finishes the change after that. */
    fun testLateStopOfAnUnfinishedChange_isResumed() = forEachChange { change, lldb, communicator ->
        lldb.answersEndMarkers = false
        communicator.resume()
        change(communicator)
        Thread.sleep(2_100)
        lldb.stopWith(SIGTRAP)
        assertTrue(communicator.resumeAfterBreakpointChange())
    }

    fun testQuestionThatChangesNothing_doesNotCount() = ScriptedLldb().use { lldb ->
        lldb.communicator.resume()
        lldb.communicator.ask(LldbQuestion.stoppedAtPc, timeoutMs = 0)
        lldb.stopWith(SIGTRAP)
        assertFalse(lldb.communicator.resumeAfterBreakpointChange())
    }

    fun testAddressBreakpointHit_isNotAStepOrAnotherBreakpoint() {
        val ledger = GdbstubBreakpointLedger()
        ledger.addAddressBreakpoint(1, 0x5CuL)
        ledger.addLineBreakpoint(2)
        ledger.addAddressBreakpoint(3, 0x60uL)
        ledger.markRemoved(3)
        assertTrue(ledger.isAddressBreakpointHit(listOf("1.1"), lastRunCommandWasStep = false))
        assertTrue(ledger.isAddressBreakpointHit(listOf("2.1", "1.1"), lastRunCommandWasStep = false))
        assertFalse(ledger.isAddressBreakpointHit(listOf("1.1"), lastRunCommandWasStep = true))
        for (other in listOf(emptyList(), listOf("2.1"), listOf("3.1"), listOf("9.1"))) {
            assertFalse("$other", ledger.isAddressBreakpointHit(other, lastRunCommandWasStep = false))
        }
    }

    private fun forEachChange(check: ((LldbCommunicator) -> Unit, ScriptedLldb, LldbCommunicator) -> Unit) {
        for ((name, change) in changes) {
            try {
                ScriptedLldb().use { check(change, it, it.communicator) }
            } catch (e: AssertionError) {
                throw AssertionError("$name: ${e.message}", e)
            }
        }
    }

    private fun ScriptedLldb.stopWith(reason: String) {
        stdout(reason)
        assertNotNull(communicator.waitForStopEvent(ScriptedLldb.WAIT_MS))
    }

    private companion object {
        const val SIGTRAP = "* thread #1, stop reason = signal SIGTRAP"
    }
}
