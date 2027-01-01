package org.jetbrains.hexana.breakpoints

import org.junit.Assert.assertEquals
import org.junit.Test

/** When a text field of a WAT row counts as left, which is when its edit is written to the document. */
class FieldLeaveGuardTest {
    private var isMenuShowing = false
    private var left = 0
    private val guard = FieldLeaveGuard(isMenuShowing = { isMenuShowing }, onLeave = { left++ })

    @Test
    fun normalLoss_leavesAtOnce() {
        guard.focusChanged(true)
        guard.focusChanged(false)
        assertEquals(1, left)
        guard.menuSettled()
        assertEquals("only once", 1, left)
    }

    /** Compose reports "not focused" when the field appears, before it gets the focus. */
    @Test
    fun fieldWithoutFocusYet_isNotLeft() {
        guard.focusChanged(false)
        guard.menuSettled()
        assertEquals(0, left)
    }

    @Test
    fun lossToTheMenu_andFocusBack_neverLeaves() {
        guard.focusChanged(true)
        isMenuShowing = true
        guard.focusChanged(false)
        assertEquals("not while the menu shows", 0, left)
        guard.focusChanged(true)
        isMenuShowing = false
        guard.menuSettled()
        assertEquals(0, left)
    }

    @Test
    fun lossToTheMenu_withoutReturn_leavesOnceAfterSettling() {
        guard.focusChanged(true)
        isMenuShowing = true
        guard.focusChanged(false)
        assertEquals("not while the menu shows", 0, left)
        isMenuShowing = false
        guard.menuSettled()
        assertEquals(1, left)
        guard.menuSettled()
        assertEquals("only once", 1, left)
    }

    /** Compose may keep the field focused while the menu is open. */
    @Test
    fun focusNeverLost_neverLeaves() {
        guard.focusChanged(true)
        isMenuShowing = true
        isMenuShowing = false
        guard.menuSettled()
        assertEquals(0, left)
    }

    @Test
    fun afterAMenu_aNormalLossLeavesAgain() {
        guard.focusChanged(true)
        isMenuShowing = true
        guard.focusChanged(false)
        guard.focusChanged(true)
        isMenuShowing = false
        guard.menuSettled()
        guard.focusChanged(false)
        assertEquals(1, left)
    }
}
