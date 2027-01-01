package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.project.DumbAware
import com.intellij.testFramework.TestActionEvent
import com.intellij.xdebugger.XDebuggerBundle
import org.jetbrains.hexana.ui.panel.GutterMark
import javax.swing.JPanel

/** The items of the menu on a gutter mark, and what they do to both stores. */
class BreakpointMenuTest : BreakpointMirrorTestCase() {
    private val host = JPanel()

    // ---- Items ----

    fun testEnabledBreakpoint_offersDisable() {
        val menu = menuFor(addMirrored())
        assertEquals(listOf(DISABLE, REMOVE, null, EDIT), menu.map { if (it is Separator) null else presentation(it).text })
        assertTrue(presentation(menu[0]).isEnabled)
        assertTrue(presentation(menu[1]).isEnabled)
    }

    fun testDisabledBreakpoint_offersEnable() {
        val id = addMirrored()
        mirror.setEnabled(id, false)
        val menu = menuFor(id)
        assertEquals(listOf(ENABLE, REMOVE, null, EDIT), menu.map { if (it is Separator) null else presentation(it).text })
        assertTrue(presentation(menu[0]).isEnabled)
    }

    fun testStaleAndDisabled_enableIsGreyedWithTheReason() {
        val id = addMirrored()
        registry.markStale(id)
        settle()
        val menu = menuFor(id)
        val enable = presentation(menu[0])
        assertEquals(ENABLE, enable.text)
        assertFalse(enable.isEnabled)
        assertTrue("greyed, not hidden", enable.isVisible)
        assertEquals(
            "The instruction was not found after the binary changed. Remove the breakpoint and set it again.",
            enable.description,
        )

        assertTrue(presentation(menu[1]).isEnabled)
        perform(menu[1])
        assertNull(entryOrNull(id) ?: xbpOrNull(id))
    }

    fun testStaleAndEnabled_disableWorks() {
        val id = addMirrored()
        registry.markStale(id)
        settle()
        xbp(id).isEnabled = true
        assertBoth(id, enabled = true)

        val disable = menuFor(id)[0]
        assertEquals(DISABLE, presentation(disable).text)
        assertTrue(presentation(disable).isEnabled)
        perform(disable)
        assertBoth(id, enabled = false)
    }

    // ---- What the items do ----

    fun testItems_changeBothStores() {
        val id = addMirrored()
        perform(menuFor(id)[0])
        assertBoth(id, enabled = false)
        perform(menuFor(id)[0])
        assertBoth(id, enabled = true)
        perform(menuFor(id)[1])
        assertNull(entryOrNull(id) ?: xbpOrNull(id))
    }

    /** The menu can be older than the breakpoint: the dialog, another view or a second click may have been faster. */
    fun testItem_setsTheStateItNames() {
        val id = addMirrored()
        val disable = menuFor(id)[0]
        perform(disable)
        perform(disable)
        assertBoth(id, enabled = false)

        val enable = menuFor(id)[0]
        xbp(id).isEnabled = true
        perform(enable)
        assertBoth(id, enabled = true)

        manager.removeBreakpoint(xbp(id))
        perform(enable)
        perform(menuFor(GutterMark(id, enabled = true, rehomed = false, stale = false, state = null, detail = null))[1])
        settle()
        assertNull("a breakpoint that is gone stays gone", entryOrNull(id) ?: xbpOrNull(id))
    }

    // ---- "Edit in Breakpoints Dialog" ----

    fun testEdit_runsThePlatformAction() {
        val platform = PlatformAction(isEnabled = true)
        withViewBreakpoints(platform) {
            val edit = menuFor(addMirrored()).last()
            assertTrue(presentation(edit).isEnabled)
            assertEquals("the check does not open the dialog", 0, platform.performed)
            perform(edit)
            waitFor("the platform action runs") { platform.performed > 0 }
            assertEquals(1, platform.performed)
        }
    }

    fun testEdit_isGreyedWhenThePlatformActionIsDisabled() = withViewBreakpoints(PlatformAction(isEnabled = false)) {
        assertFalse(presentation(menuFor(addMirrored()).last()).isEnabled)
    }

    fun testEdit_isGreyedWithoutThePlatformAction() = withViewBreakpoints(null) {
        val menu = menuFor(addMirrored())
        assertEquals(EDIT, presentation(menu.last()).text)
        assertFalse(presentation(menu.last()).isEnabled)
        assertTrue("the other items work", presentation(menu[0]).isEnabled)
    }

    /** Stands for the action that opens the dialog, which is modal. */
    private class PlatformAction(private val isEnabled: Boolean) : AnAction("Test"), DumbAware {
        var performed = 0

        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = isEnabled
        }

        override fun actionPerformed(e: AnActionEvent) {
            performed++
        }
    }

    private fun withViewBreakpoints(replacement: AnAction?, test: () -> Unit) {
        val actions = ActionManager.getInstance()
        val original = actions.getAction(VIEW_BREAKPOINTS) ?: error("the IDE has no action $VIEW_BREAKPOINTS")
        actions.unregisterAction(VIEW_BREAKPOINTS)
        try {
            if (replacement != null) actions.registerAction(VIEW_BREAKPOINTS, replacement)
            test()
        } finally {
            if (replacement != null) actions.unregisterAction(VIEW_BREAKPOINTS)
            actions.registerAction(VIEW_BREAKPOINTS, original)
        }
    }

    // ---- Helpers ----

    private fun menuFor(id: String): List<AnAction> = with(entry(id)) {
        menuFor(GutterMark(id, enabled = enabled, rehomed = rehomed, stale = stale, state = null, detail = null))
    }

    private fun menuFor(mark: GutterMark): List<AnAction> =
        breakpointMenuGroup(project, mark, host).getChildren(TestActionEvent.createTestEvent()).toList()

    private fun presentation(action: AnAction): Presentation {
        val event = TestActionEvent.createTestEvent(action)
        action.update(event)
        return event.presentation
    }

    private fun perform(action: AnAction) = action.actionPerformed(TestActionEvent.createTestEvent(action))

    private companion object {
        const val VIEW_BREAKPOINTS = "ViewBreakpoints"
        const val EDIT = "Edit in Breakpoints Dialog\u2026"
        val DISABLE: String = XDebuggerBundle.message("xdebugger.disable.breakpoint.action.text")
        val ENABLE: String = XDebuggerBundle.message("xdebugger.enable.breakpoint.action.text")
        val REMOVE: String = XDebuggerBundle.message("xdebugger.remove.line.breakpoint.action.text")
    }
}
