package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.GdbstubBreakpointLedger.Owner
import org.jetbrains.hexana.run.GdbstubBreakpointLedger.StopAction

/** LLDB's ids decide whose stop it is, and all ids of a stop count. */
class GdbstubBreakpointLedgerTest : UsefulTestCase() {

    private val ledger by lazy {
        GdbstubBreakpointLedger().apply {
            addAddressBreakpoint(ADDRESS_LIVE, 0x10u)
            addAddressBreakpoint(ADDRESS_REMOVED, 0x20u)
            addLineBreakpoint(LINE_LIVE)
            addLineBreakpoint(LINE_REMOVED)
            markRemoved(ADDRESS_REMOVED)
            markRemoved(LINE_REMOVED)
        }
    }

    fun testOneId() {
        assertStop(Owner.LIVE, StopAction.PRESENT, ADDRESS_LIVE)
        assertStop(Owner.REMOVED, StopAction.RESUME, ADDRESS_REMOVED)
        assertStop(Owner.REMOVED, StopAction.RESUME, LINE_REMOVED)
        assertStop(Owner.NOT_OURS, StopAction.CONTINUE_AS_BEFORE, LINE_LIVE)
        assertStop(Owner.NOT_OURS, StopAction.CONTINUE_AS_BEFORE, UNKNOWN)
    }

    /** Wasmtime's internal stops have no id. They keep going the old way. */
    fun testNoId() {
        assertStop(Owner.NOT_OURS, StopAction.CONTINUE_AS_BEFORE)
        assertEquals(Owner.NOT_OURS, ledger.ownerOf(listOf("")))
    }

    fun testTwoIds_inEitherOrder() {
        assertStopInEitherOrder(Owner.LIVE, StopAction.PRESENT, LINE_LIVE, ADDRESS_LIVE)
        assertStopInEitherOrder(Owner.LIVE, StopAction.PRESENT, LINE_REMOVED, ADDRESS_LIVE)
        assertStopInEitherOrder(Owner.LIVE, StopAction.PRESENT, UNKNOWN, ADDRESS_LIVE)
        assertStopInEitherOrder(Owner.NOT_OURS, StopAction.CONTINUE_AS_BEFORE, ADDRESS_REMOVED, LINE_LIVE)
        assertStopInEitherOrder(Owner.NOT_OURS, StopAction.CONTINUE_AS_BEFORE, ADDRESS_REMOVED, UNKNOWN)
        assertStopInEitherOrder(Owner.REMOVED, StopAction.RESUME, ADDRESS_REMOVED, LINE_REMOVED)
    }

    /** The step ends here instead of turning into a run. */
    fun testStepThatEndsOnARemovedBreakpoint_isPresented() {
        assertEquals(StopAction.PRESENT, ledger.actionFor(ids(ADDRESS_REMOVED), lastRunCommandWasStep = true))
        assertEquals(StopAction.PRESENT, ledger.actionFor(ids(LINE_REMOVED), lastRunCommandWasStep = true))
        assertEquals(StopAction.PRESENT, ledger.actionFor(ids(ADDRESS_LIVE), lastRunCommandWasStep = true))
        assertEquals(StopAction.CONTINUE_AS_BEFORE, ledger.actionFor(ids(LINE_LIVE), lastRunCommandWasStep = true))
        assertEquals(StopAction.CONTINUE_AS_BEFORE, ledger.actionFor(emptyList(), lastRunCommandWasStep = true))
    }

    fun testNumberBeforeTheDotCounts() {
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("$ADDRESS_LIVE.2")))
        assertEquals("11.1 is not breakpoint 1", Owner.NOT_OURS, ledger.ownerOf(listOf("$ADDRESS_LIVE$ADDRESS_LIVE.1")))
    }

    fun testParkedDeletion_marksAsRemovedAtOnce_andIsSentOnce() {
        ledger.parkDeletion(ADDRESS_LIVE)
        ledger.parkDeletion(LINE_LIVE)
        assertEquals(Owner.REMOVED, ledger.ownerOf(ids(ADDRESS_LIVE, LINE_LIVE)))

        val deleted = mutableListOf<Int>()
        ledger.applyParkedDeletions { id ->
            deleted += id
            // A second caller that comes in while this one sends must not send the same id.
            ledger.applyParkedDeletions { deleted += it; true }
            true
        }
        ledger.applyParkedDeletions { deleted += it; true }
        assertSameElements(deleted, ADDRESS_LIVE, LINE_LIVE)
        assertEquals("stays removed after the deletion", Owner.REMOVED, ledger.ownerOf(ids(ADDRESS_LIVE, LINE_LIVE)))
    }

    fun testDeletionThatWasNotSent_staysParked() {
        ledger.parkDeletion(ADDRESS_LIVE)
        var attempts = 0
        ledger.applyParkedDeletions { attempts++; false }
        assertEquals(1, attempts)
        val deleted = mutableListOf<Int>()
        ledger.applyParkedDeletions { deleted += it; true }
        assertEquals(listOf(ADDRESS_LIVE), deleted)
    }

    fun testTakeOver_cancelsTheDeletionAtThatAddress() {
        ledger.parkDeletion(ADDRESS_LIVE)
        assertNull("other address", ledger.takeOverParkedDeletion(0x11u))
        assertEquals(ADDRESS_LIVE, ledger.takeOverParkedDeletion(0x10u))
        assertEquals(Owner.LIVE, ledger.ownerOf(ids(ADDRESS_LIVE)))
        assertNull("taken over once", ledger.takeOverParkedDeletion(0x10u))
        ledger.applyParkedDeletions { fail("deletes $it"); true }
    }

    fun testTakeOver_needsAParkedDeletion() {
        assertNull("live", ledger.takeOverParkedDeletion(0x10u))
        assertNull("removed, but its deletion is not parked", ledger.takeOverParkedDeletion(0x20u))
    }

    private fun ids(vararg numbers: Int) = numbers.map { "$it.1" }

    private fun assertStop(owner: Owner, action: StopAction, vararg numbers: Int) {
        val ids = ids(*numbers)
        assertEquals("$ids", owner, ledger.ownerOf(ids))
        assertEquals("$ids", action, ledger.actionFor(ids, lastRunCommandWasStep = false))
    }

    private fun assertStopInEitherOrder(owner: Owner, action: StopAction, first: Int, second: Int) {
        assertStop(owner, action, first, second)
        assertStop(owner, action, second, first)
    }

    private companion object {
        const val ADDRESS_LIVE = 1
        const val ADDRESS_REMOVED = 2
        const val LINE_LIVE = 3
        const val LINE_REMOVED = 4
        const val UNKNOWN = 9
    }
}
