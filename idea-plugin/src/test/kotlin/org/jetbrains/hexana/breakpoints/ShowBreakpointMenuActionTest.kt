package org.jetbrains.hexana.breakpoints

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.keymap.Keymap
import com.intellij.openapi.keymap.ex.KeymapManagerEx
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.ui.panel.GutterMark
import javax.swing.JPanel

/**
 * Which keys open the menu. The keys are those of two platform actions. They belong to the menu only while the focused row
 * has a mark, so that the IDE's own actions run everywhere else.
 */
class ShowBreakpointMenuActionTest : BasePlatformTestCase() {
    private val host = JPanel()
    private lateinit var handler: RecordingHandler
    private lateinit var originalKeymap: Keymap

    override fun setUp() {
        super.setUp()
        val keymaps = KeymapManagerEx.getInstanceEx()
        originalKeymap = keymaps.activeKeymap
        // Own keys, because the macOS keymap has none for the popup menu.
        keymaps.activeKeymap = originalKeymap.deriveKeymap("breakpoint menu test").apply {
            for ((action, key) in listOf("EditBreakpoint" to editKey, "ShowPopupMenu" to popupKey)) {
                removeAllActionShortcuts(action)
                addShortcut(action, key)
            }
        }
        handler = RecordingHandler()
    }

    override fun tearDown() {
        try {
            handler.target = null
            KeymapManagerEx.getInstanceEx().activeKeymap = originalKeymap
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testCellWithMark_hasBothKeys() {
        handler.target = target(mark("bp-1"), cellFocused = true)
        assertEquals(setOf(editKey, popupKey), menuKeys())
    }

    fun testInstructionOfARowWithMark_hasOnlyTheEditKey() {
        handler.target = target(mark("bp-1"), cellFocused = false)
        assertEquals(setOf(editKey), menuKeys())
    }

    fun testRowWithoutMark_hasNoKey() {
        handler.target = target(null, cellFocused = true)
        assertEquals(emptySet<Shortcut>(), menuKeys())
        handler.target = target(null, cellFocused = false)
        assertEquals(emptySet<Shortcut>(), menuKeys())
    }

    fun testKeysFollowTheFocusAndTheMark() {
        assertEquals("nothing has the focus yet", emptySet<Shortcut>(), menuKeys())
        handler.target = target(mark("bp-1"), cellFocused = true)
        handler.target = target(mark("bp-1"), cellFocused = false)
        assertEquals("from the cell to the instruction", setOf(editKey), menuKeys())
        handler.target = target(null, cellFocused = false)
        assertEquals("the breakpoint is removed", emptySet<Shortcut>(), menuKeys())
        handler.target = target(mark("bp-2"), cellFocused = true)
        assertEquals("and set again", setOf(editKey, popupKey), menuKeys())
        handler.target = null
        assertEquals("the focus leaves the row", emptySet<Shortcut>(), menuKeys())
    }

    fun testAction_opensTheMenuAtTheCell() {
        val mark = mark("bp-1")
        handler.target = target(mark, cellFocused = true)
        val action = ActionUtil.getActions(host).single { it is ShowBreakpointMenuAction }
        val event = TestActionEvent.createTestEvent(action)
        action.update(event)
        assertTrue(event.presentation.isEnabled)

        action.actionPerformed(event)

        assertEquals(listOf(Triple(mark, CELL, DENSITY)), handler.shown)
    }

    private inner class RecordingHandler : BreakpointMenuHandler(project, { host }) {
        val shown = mutableListOf<Triple<GutterMark, Offset, Density>>()

        override fun show(mark: GutterMark, position: Offset, density: Density) {
            shown += Triple(mark, position, density)
        }
    }

    private fun menuKeys(): Set<Shortcut> =
        ActionUtil.getActions(host).filterIsInstance<ShowBreakpointMenuAction>().flatMap { it.shortcutSet.shortcuts.toList() }.toSet()

    private fun target(mark: GutterMark?, cellFocused: Boolean) =
        BreakpointMenuTarget(mark = { mark }, position = { CELL }, density = DENSITY, cellFocused = cellFocused)

    private fun mark(id: String) = GutterMark(id, enabled = true, rehomed = false, stale = false, state = null, detail = null)

    private companion object {
        val CELL = Offset(4f, 36f)
        val DENSITY = Density(2f)
        val editKey: Shortcut = KeyboardShortcut.fromString("ctrl alt shift F7")
        val popupKey: Shortcut = KeyboardShortcut.fromString("ctrl alt shift F6")
    }
}
