package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1

/**
 * During a pause the Windows watchdog asks LLDB for `process status`, which prints the current stop again. That is not a
 * new stop: if its breakpoint was removed meanwhile, handling it again would resume the program without the user.
 */
class LldbRepeatedStopTest : UsefulTestCase() {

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

    fun testStatusDuringAPause_doesNotRepeatTheStop() {
        // LLDB may word the reason without an id once the breakpoint is deleted.
        for (reason in listOf(STOP_AT_1, "* thread #1, stop reason = trace", "* thread #1, stop reason = signal SIGTRAP")) {
            ScriptedLldb().use { lldb ->
                pauseAtBreakpoint(lldb)
                assertTrue(lldb.communicator.removeBreakpointById(1, onlyWhenStopped = true))
                lldb.onCommand = { if (it == STATUS) lldb.stdout(reason) }
                assertFalse(reason, lldb.communicator.queryProcessExited())
                assertNull(reason, lldb.communicator.waitForStopEvent(0))
                assertFalse(reason, lldb.communicator.isRunning)
                assertEquals(reason, listOf("continue", "breakpoint delete 1", STATUS), lldb.commands)
            }
        }
    }

    /** The answer describes the stop before the user's click on Resume. */
    fun testResumeDuringTheQuery_doesNotQueueTheOldStop() {
        pauseAtBreakpoint(lldb)
        lldb.onCommand = {
            if (it == STATUS) {
                lldb.stdout(STOP_AT_1)
                communicator.resume()
            }
        }
        assertFalse(communicator.queryProcessExited())
        assertNull(communicator.waitForStopEvent(0))
        assertTrue(communicator.isRunning)
    }

    fun testExitDuringAPause_isStillFound() {
        pauseAtBreakpoint(lldb)
        lldb.onCommand = { if (it == STATUS) lldb.stdout("Process 1 exited with status = 0 (0x00000000)") }
        assertTrue(communicator.queryProcessExited())
        assertEquals(LldbCommunicator.StopEvent.ProcessExited(0), communicator.waitForStopEvent(0))
    }

    private fun pauseAtBreakpoint(lldb: ScriptedLldb) {
        lldb.communicator.resume()
        lldb.stdout(STOP_AT_1)
        assertNotNull(lldb.communicator.waitForStopEvent(ScriptedLldb.WAIT_MS))
    }

    private companion object {
        const val STATUS = "process status"
    }
}
