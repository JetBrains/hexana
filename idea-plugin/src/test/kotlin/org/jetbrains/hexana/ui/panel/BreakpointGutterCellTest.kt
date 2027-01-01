package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.breakpoints.BreakpointMenuHandler
import org.jetbrains.hexana.breakpoints.FieldLeaveGuard
import org.jetbrains.hexana.breakpoints.LocalBreakpointMenu
import org.jetbrains.hexana.run.fake
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Test

/**
 * Clicks and focus of the gutter cell in a real Compose scene: two rows, each with a cell and an instruction, and an open
 * text field below. Skipped where skiko cannot load its native library, as [WasmWatStopRowDrawnTest].
 */
class BreakpointGutterCellTest {
    private val uiThread = QueueDispatcher()
    private val menu = RecordingHandler()
    private var marks by mutableStateOf<List<GutterMark?>>(listOf(mark("bp-1"), null))
    private val toggled = mutableListOf<Int>()
    private val instructions = List(2) { FocusRequester() }
    private val field = FocusRequester()
    private var isFieldFocused = false
    private var fieldLeft = 0
    private var frame = 0L
    private val scene = newScene()

    @After
    fun close() = scene.close()

    // ---- Menu ----

    @Test
    fun secondaryPressOpensMenu() {
        show()
        press(cell(0), PointerButton.Secondary)
        assertEquals("on the press, as in the IDE's own gutter", listOf(marks[0] to cell(0)), menu.shown)
        release(cell(0), PointerButton.Secondary)
        assertEquals("once", 1, menu.shown.size)
        assertEquals(emptyList<Int>(), toggled)
    }

    @Test
    fun secondaryPressWithoutMark() {
        show()
        click(cell(1), PointerButton.Secondary)
        assertEquals(emptyList<Any>(), menu.shown)
        assertEquals(emptyList<Int>(), toggled)
    }

    /** On macOS this is the secondary click of a mouse with one button. It must not remove the breakpoint. */
    @Test
    fun ctrlClick_isASecondaryClickOnMacOnly() {
        show()
        click(cell(0), PointerButton.Primary, PointerKeyboardModifiers(isCtrlPressed = true))
        if (SystemInfo.isMac) {
            assertEquals(listOf(marks[0] to cell(0)), menu.shown)
            assertEquals(emptyList<Int>(), toggled)
        } else {
            assertEquals(emptyList<Any>(), menu.shown)
            assertEquals(listOf(0), toggled)
        }
    }

    @Test
    fun primaryClickToggles() {
        show()
        click(cell(0), PointerButton.Primary)
        assertEquals(listOf(0), toggled)
        click(cell(1), PointerButton.Primary)
        assertEquals(listOf(0, 1), toggled)
        assertEquals(emptyList<Any>(), menu.shown)
    }

    /** A diff view has no handler. */
    @Test
    fun withoutAMenu_theCellStillToggles() {
        show(handler = null)
        click(cell(0), PointerButton.Secondary)
        assertEquals("a right click never removes", emptyList<Int>(), toggled)
        click(cell(0), PointerButton.Primary)
        assertEquals(listOf(0), toggled)
    }

    // ---- Focus ----

    @Test
    fun clickGivesFocus() {
        show()
        click(cell(1), PointerButton.Primary)
        assertTarget(null, isCell = true)
        click(cell(0), PointerButton.Secondary)
        assertTarget(marks[0], isCell = true)
        assertEquals("the cell has the focus before the menu opens", listOf(true), menu.cellFocusedWhenShown)
    }

    @Test
    fun openField_keepsTheFocusOnASecondaryPress() {
        show()
        focus(field)
        assertTrue(isFieldFocused)

        click(cell(0), PointerButton.Secondary)
        assertEquals(1, menu.shown.size)
        assertTrue("the caret stays in the field", isFieldFocused)
        assertEquals("the edit is not finished", 0, fieldLeft)

        click(cell(0), PointerButton.Primary)
        assertFalse("a left click leaves the field, as any click elsewhere", isFieldFocused)
        assertEquals(1, fieldLeft)
        assertTarget(marks[0], isCell = true)

        click(cell(0), PointerButton.Secondary)
        assertTarget(marks[0], isCell = true)
    }

    @Test
    fun focusTarget() {
        show()
        assertNull("nothing has the focus", menu.target)

        focus(instructions[0])
        assertTarget(marks[0], isCell = false)
        assertEquals("the lower left corner of the cell", Offset(LEFT, TOP + ROW), menu.target!!.position())

        marks = listOf(mark("bp-1").copy(enabled = false), null)
        draw()
        assertTarget(marks[0], isCell = false)
        marks = listOf(null, null)
        draw()
        assertTarget(null, isCell = false)
        marks = listOf(mark("bp-1"), mark("bp-2"))
        draw()

        focus(instructions[1])
        assertTarget(marks[1], isCell = false)
        click(cell(1), PointerButton.Secondary)
        assertTarget(marks[1], isCell = true)

        focus(instructions[0])
        assertTarget(marks[0], isCell = false)
        marks = listOf(mark("bp-1"), mark("bp-2").copy(enabled = false))
        draw()
        assertTarget(marks[0], isCell = false)

        focus(field)
        assertNull("the focus left the rows", menu.target)
    }

    // ---- Scene ----

    private class RecordingHandler : BreakpointMenuHandler(fake<Project> { _, _ -> null }, { null }) {
        val shown = mutableListOf<Pair<GutterMark?, Offset>>()
        val cellFocusedWhenShown = mutableListOf<Boolean?>()

        override fun show(mark: GutterMark, position: Offset, density: Density) {
            shown += mark to position
            cellFocusedWhenShown += target?.cellFocused
        }
    }

    private fun show(handler: BreakpointMenuHandler? = menu) {
        scene.setContent {
            CompositionLocalProvider(LocalBreakpointMenu provides handler) {
                Column(Modifier.padding(start = LEFT.dp, top = TOP.dp)) {
                    for (row in 0..1) {
                        Row(Modifier.breakpointMenuRow(marks[row])) {
                            BreakpointGutterCell(
                                mark = marks[row],
                                onToggle = { toggled += row },
                                icon = { Box(Modifier.size(8.dp)) },
                            )
                            Box(Modifier.size(50.dp, ROW.dp).focusRequester(instructions[row]).focusable())
                        }
                    }
                    val guard = remember { FieldLeaveGuard(isMenuShowing = { false }, onLeave = { fieldLeft++ }) }
                    Box(
                        Modifier.size(50.dp, ROW.dp)
                            .focusRequester(field)
                            .onFocusChanged {
                                isFieldFocused = it.isFocused
                                handler?.fieldFocusChanged(guard, field, it.isFocused)
                            }
                            .focusable()
                    )
                }
            }
        }
        draw()
    }

    private fun draw() = repeat(3) {
        uiThread.runTasks()
        scene.render(frame++ * 16_000_000L).close()
    }

    private fun focus(requester: FocusRequester) {
        requester.requestFocus()
        draw()
    }

    private fun assertTarget(mark: GutterMark?, isCell: Boolean) {
        val target = menu.target ?: throw AssertionError("no row is the target")
        assertEquals(mark, target.mark())
        assertEquals("the cell itself has the focus", isCell, target.cellFocused)
    }

    private fun cell(row: Int) = Offset(LEFT + 8, TOP + row * ROW + 8)

    private fun click(at: Offset, button: PointerButton, keys: PointerKeyboardModifiers = PointerKeyboardModifiers()) {
        press(at, button, keys)
        release(at, button, keys)
    }

    private fun press(at: Offset, button: PointerButton, keys: PointerKeyboardModifiers = PointerKeyboardModifiers()) {
        val pressed = PointerButtons(
            isPrimaryPressed = button == PointerButton.Primary,
            isSecondaryPressed = button == PointerButton.Secondary,
        )
        send(PointerEventType.Press, at, pressed, button, keys)
    }

    private fun release(at: Offset, button: PointerButton, keys: PointerKeyboardModifiers = PointerKeyboardModifiers()) =
        send(PointerEventType.Release, at, PointerButtons(), button, keys)

    private fun send(type: PointerEventType, at: Offset, pressed: PointerButtons, button: PointerButton, keys: PointerKeyboardModifiers) {
        // Two clicks in a row are 1 s apart, so they are no double click.
        if (type == PointerEventType.Press) time += 1_000 else time += 20
        scene.sendPointerEvent(type, at, timeMillis = time, buttons = pressed, keyboardModifiers = keys, button = button)
        draw()
    }

    private var time = 0L

    private fun newScene(): ImageComposeScene = try {
        ImageComposeScene(200, 200, Density(1f), uiThread)
    } catch (e: LinkageError) {
        val missing = nativeLibrary.missingBecauseOf(e) ?: throw e
        val reason = "skiko cannot load its native library, so nothing can be drawn: $missing"
        println("[BreakpointGutterCellTest] SKIPPED: $reason")
        throw AssumptionViolatedException(reason, e)
    }

    private companion object {
        const val LEFT = 20f
        const val TOP = 30f
        const val ROW = 16f
        val nativeLibrary = NativeLibraryFailure()

        fun mark(id: String) = GutterMark(id, enabled = true, rehomed = false, stale = false, state = null, detail = null)
    }
}
