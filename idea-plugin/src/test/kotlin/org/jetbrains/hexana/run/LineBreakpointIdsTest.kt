package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.GdbstubBreakpointLedger.Owner
import org.jetbrains.hexana.run.GdbstubLineBreakpoints.FirstStop
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import java.util.concurrent.ConcurrentHashMap

/** Line breakpoints are found and deleted by the id LLDB gave them, not by their position in a list. */
class LineBreakpointIdsTest : UsefulTestCase() {

    private lateinit var lldb: ScriptedLldb
    private val ledger = GdbstubBreakpointLedger()
    private val lines by lazy { GdbstubLineBreakpoints<String>(ledger, lldb.communicator, changeOnlyWhenStopped = true) }

    /** LLDB numbers breakpoints one after the other. */
    private var nextId = 1

    override fun setUp() {
        super.setUp()
        lldb = ScriptedLldb()
        // A pending line breakpoint is normal: it has an id and no locations.
        lldb.onQuestion = { if (it.kind == "breakpoint") lldb.answerBreakpoint(it, nextId++, locations = 0) else lldb.answerStopCheck(it) }
    }

    override fun tearDown() {
        try {
            lldb.close()
        } finally {
            super.tearDown()
        }
    }

    fun testNumbersMapToTheRightBreakpoint_afterAddressBreakpointsTookSome() {
        ledger.addAddressBreakpoint(nextId++, 0x10u)
        send("a")
        ledger.addAddressBreakpoint(nextId++, 0x20u)
        send("b")

        assertNull(lines.breakpointFor(listOf("1.1")))
        assertEquals("a", lines.breakpointFor(listOf("2.1")))
        assertNull(lines.breakpointFor(listOf("3.1")))
        assertEquals("b", lines.breakpointFor(listOf("4.2")))
        assertEquals("every id is tried", "b", lines.breakpointFor(listOf("3.1", "4.1")))
        assertNull(lines.breakpointFor(emptyList()))
        assertEquals(
            listOf("a", "b").map { "breakpoint set --file \"$it.rs\" --line 3" },
            lldb.breakpointCommands,
        )
    }

    fun testRemove_deletesOnlyItsOwnId() {
        send("a")
        send("b")
        lines.remove("a")

        assertEquals(listOf("breakpoint delete 1"), deletions())
        assertNull(lines.breakpointFor(listOf("1.1")))
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("1.1")))
        assertEquals("b", lines.breakpointFor(listOf("2.1")))
    }

    fun testRemoveWhileRunning_waitsForTheNextStop() {
        send("a")
        lldb.communicator.resume()
        lines.remove("a")
        assertEmpty(deletions())
        assertEquals("removed at once", Owner.REMOVED, ledger.ownerOf(listOf("1.1")))

        lldb.stdout(STOP_AT_1)
        assertNotNull(lldb.communicator.waitForStopEvent(ScriptedLldb.WAIT_MS))
        repeat(2) { applyParkedDeletions() }
        assertEquals(listOf("breakpoint delete 1"), deletions())
    }

    /** WAMR deletes at once, as before. */
    fun testRemoveWhileRunning_isSentAtOnce_withoutTheFlag() {
        val wamrLines = GdbstubLineBreakpoints<String>(ledger, lldb.communicator, changeOnlyWhenStopped = false)
        wamrLines.send("a", "a.rs", 3, ScriptedLldb.WAIT_MS)
        lldb.communicator.resume()
        wamrLines.remove("a")
        assertEquals(listOf("breakpoint delete 1"), deletions())
    }

    /** The user drags the second breakpoint while LLDB answers for the first one. */
    fun testMovedWhileAnotherOneIsSent_isSetAtItsNewLineOnly() {
        val registered = ConcurrentHashMap(mapOf("a" to ("/src/a.rs" to 3), "b" to ("/src/b.rs" to 3)))
        lldb.onQuestion = {
            if (lldb.questions.size == 1) {
                registered.remove("b")
                registered["b"] = "/src/b.rs" to 7
            }
            lldb.answerBreakpoint(it, nextId++)
        }
        repeat(2) { lines.sendNew(registered, { ScriptedLldb.WAIT_MS }) { _, _, _ -> } }
        assertEquals(listOf(SET_A, "breakpoint set --file \"b.rs\" --line 7"), lldb.breakpointCommands)
        assertEquals("b", lines.breakpointFor(listOf("2.1")))
    }

    fun testMovedWhileItIsSent_replacesTheOldLine() {
        val registered = ConcurrentHashMap(mapOf("a" to ("/src/a.rs" to 3)))
        lldb.onQuestion = {
            registered.remove("a")
            registered["a"] = "/src/a.rs" to 7
            lldb.answerBreakpoint(it, nextId++)
        }
        repeat(2) { lines.sendNew(registered, { ScriptedLldb.WAIT_MS }) { _, _, _ -> } }
        assertEquals(
            listOf(SET_A, "breakpoint delete 1", "breakpoint set --file \"a.rs\" --line 7"),
            lldb.breakpointCommands,
        )
        assertEquals("a", lines.breakpointFor(listOf("2.1")))
    }

    fun testRemovedWhileItIsSent_isDeleted() {
        val registered = ConcurrentHashMap(mapOf("a" to ("/src/a.rs" to 3)))
        lldb.onQuestion = {
            registered.clear()
            lldb.answerBreakpoint(it, nextId++)
        }
        lines.sendNew(registered, { ScriptedLldb.WAIT_MS }) { _, _, _ -> }
        assertEquals(listOf(SET_A, "breakpoint delete 1"), lldb.breakpointCommands)
    }

    fun testRemovedBeforeTheAnswer_isDeletedAtTheNextStop() {
        lldb.onQuestion = {}
        assertNull(lines.send("a", "a.rs", 3, timeoutMs = 100))
        lines.remove("a")
        lldb.answerBreakpoint(lldb.questions.single(), id = 5, locations = 0)
        lldb.sync()
        assertEmpty("the output thread must not send commands", deletions())
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("5.1")))
        assertNull(lines.breakpointFor(listOf("5.1")))

        applyParkedDeletions()
        assertEquals(listOf("breakpoint delete 5"), deletions())
    }

    fun testLateAnswer_givesTheBreakpointItsId() {
        lldb.onQuestion = {}
        assertNull(lines.send("a", "a.rs", 3, timeoutMs = 100))
        lldb.answerBreakpoint(lldb.questions.single(), id = 5)
        lldb.sync()
        assertEquals("a", lines.breakpointFor(listOf("5.1")))
    }

    // ---- First stop ----

    fun testFirstStop_onALineBreakpoint_byAddressOrByLine() {
        ledger.addAddressBreakpoint(nextId++, 0x10u)
        send("a")
        answerStopChecks(atPc = listOf(2))
        assertEquals(FirstStop.Line("a"), firstStop())
        answerStopChecks(atLine = listOf(2))
        assertEquals(FirstStop.Line("a"), firstStop())
    }

    fun testFirstStop_onAnAddressBreakpoint() {
        ledger.addAddressBreakpoint(nextId++, 0x10u)
        answerStopChecks(atPc = listOf(1))
        assertEquals("without any line breakpoint", FirstStop.Address, firstStop())
        send("a")
        answerStopChecks(atPc = listOf(2, 1))
        assertEquals("a live address breakpoint wins", FirstStop.Address, firstStop())
    }

    /** At pc 0x0 the line is not valid and LLDB finds nothing. `LldbAnswerRealLldbTest` checks LLDB's side. */
    fun testFirstStop_thatMatchesNothing() {
        ledger.addAddressBreakpoint(nextId++, 0x10u)
        send("a")
        answerStopChecks()
        assertEquals(FirstStop.None, firstStop())
        answerStopChecks(atPc = listOf(9), atLine = listOf(9))
        assertEquals("unknown id", FirstStop.None, firstStop())
    }

    fun testFirstStop_asksNothingWithoutBreakpoints() {
        assertEquals(FirstStop.None, firstStop())
        assertEmpty(lldb.written)
    }

    private fun send(name: String) = assertNotNull(lines.send(name, "$name.rs", 3, ScriptedLldb.WAIT_MS))

    private fun firstStop() = lines.checkFirstStop { ScriptedLldb.WAIT_MS }

    private fun answerStopChecks(atPc: List<Int> = emptyList(), atLine: List<Int> = emptyList()) {
        lldb.onQuestion = {
            when (it.kind) {
                "breakpoint" -> lldb.answerBreakpoint(it, nextId++, locations = 0)
                "stopped-at-pc" -> lldb.answerStopCheck(it, *atPc.toIntArray())
                "stopped-at-line" -> lldb.answerStopCheck(it, *atLine.toIntArray())
            }
        }
    }

    private fun applyParkedDeletions() = ledger.applyParkedDeletions { lldb.communicator.removeBreakpointById(it, onlyWhenStopped = true) }

    private companion object {
        const val SET_A = "breakpoint set --file \"a.rs\" --line 3"
    }

    private fun deletions() = lldb.commands.filter { it.startsWith("breakpoint delete") }
}
