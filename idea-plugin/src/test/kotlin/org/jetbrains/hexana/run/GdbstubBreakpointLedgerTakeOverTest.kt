package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.run.GdbstubBreakpointLedger.Owner

/** A line breakpoint can have several LLDB ids. They are taken over together. */
class GdbstubBreakpointLedgerTakeOverTest : UsefulTestCase() {

    private val ledger = GdbstubBreakpointLedger().apply {
        addAddressBreakpoint(ADDRESS_LIVE, 0x10u)
        addLineBreakpoint(LINE_LIVE)
    }

    fun testTakeOverOfSeveral_isAllOrNothing() {
        assertFalse(ledger.takeOverParkedDeletions(emptyList()))
        ledger.parkDeletion(LINE_LIVE)
        assertFalse("one is not parked", ledger.takeOverParkedDeletions(listOf(LINE_LIVE, ADDRESS_LIVE)))
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("$LINE_LIVE.1")))

        ledger.parkDeletion(ADDRESS_LIVE)
        assertTrue(ledger.takeOverParkedDeletions(listOf(LINE_LIVE, ADDRESS_LIVE)))
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("$ADDRESS_LIVE.1")))
        ledger.applyParkedDeletions { fail("deletes $it"); true }
    }

    private companion object {
        const val ADDRESS_LIVE = 1
        const val LINE_LIVE = 3
    }
}
