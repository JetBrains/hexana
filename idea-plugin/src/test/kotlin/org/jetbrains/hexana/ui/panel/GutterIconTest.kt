package org.jetbrains.hexana.ui.panel

import org.jetbrains.hexana.shared.MaterializationState
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import org.junit.Assert.assertEquals
import org.junit.Test

/** The icon and the screen reader text of every state of a breakpoint. The first state that matches wins. */
class GutterIconTest {

    @Test
    fun noSession() = assertIcon(AllIconsKeys.Debugger.Db_set_breakpoint, "Breakpoint", mark())

    @Test
    fun verified() = assertIcon(
        AllIconsKeys.Debugger.Db_verified_breakpoint, "Breakpoint, set in the debugger", mark(state = MaterializationState.VERIFIED),
    )

    @Test
    fun failed() = assertIcon(
        AllIconsKeys.Debugger.Db_invalid_breakpoint, "Breakpoint, not set in the debugger", mark(state = MaterializationState.FAILED),
    )

    @Test
    fun pendingAndDegraded_areNotConfirmed() {
        for (state in listOf(MaterializationState.PENDING, MaterializationState.DEGRADED)) {
            assertIcon(AllIconsKeys.Debugger.Db_set_breakpoint, "Breakpoint, not confirmed by the debugger", mark(state = state))
        }
    }

    @Test
    fun disabled_winsOverTheSession() {
        for (state in MaterializationState.entries + null) {
            assertIcon(AllIconsKeys.Debugger.Db_disabled_breakpoint, "Disabled breakpoint", mark(enabled = false, state = state))
        }
    }

    @Test
    fun stale_winsOverEverything() {
        for (enabled in listOf(false, true)) {
            for (state in MaterializationState.entries + null) {
                val mark = mark(enabled = enabled, stale = true, state = state)
                assertIcon(AllIconsKeys.Debugger.Db_obsolete, "Breakpoint, instruction not found", mark)
            }
        }
    }

    private fun assertIcon(key: IconKey, text: String, mark: GutterMark) {
        val actual = gutterIcon(mark)
        assertEquals("icon of $mark", key, actual.key)
        assertEquals("text of $mark", text, actual.text)
    }

    private fun mark(enabled: Boolean = true, stale: Boolean = false, state: MaterializationState? = null) =
        GutterMark("bp", enabled = enabled, rehomed = false, stale = stale, state = state, detail = null)
}
