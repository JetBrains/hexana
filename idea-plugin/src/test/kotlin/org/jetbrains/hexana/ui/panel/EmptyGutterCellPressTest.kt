package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.intellij.openapi.project.Project
import org.jetbrains.hexana.breakpoints.BreakpointMenuHandler
import org.jetbrains.hexana.breakpoints.LocalBreakpointMenu
import org.jetbrains.hexana.run.fake
import org.junit.Assert.assertEquals
import org.junit.AssumptionViolatedException
import org.junit.Test

/** The text selection around the rows opens a "Copy" menu on a right press that nobody consumed. */
class EmptyGutterCellPressTest {
    private val uiThread = QueueDispatcher()

    /** For every press that the area around the cell sees: whether the cell consumed it. */
    private val consumed = mutableListOf<Boolean>()

    @Test
    fun aRightPressOnAnEmptyCell_isConsumed() {
        val scene = newScene()
        try {
            scene.setContent {
                CompositionLocalProvider(LocalBreakpointMenu provides BreakpointMenuHandler(fake<Project> { _, _ -> null }, { null })) {
                    Box(
                        Modifier.pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.type == PointerEventType.Press) consumed += event.changes.all { it.isConsumed }
                                }
                            }
                        },
                    ) {
                        BreakpointGutterCell(mark = null, onToggle = {}, icon = { Box(Modifier.size(8.dp)) })
                    }
                }
            }
            draw(scene)
            scene.sendPointerEvent(
                PointerEventType.Press, Offset(8f, 8f), timeMillis = 1_000,
                buttons = PointerButtons(isSecondaryPressed = true), button = PointerButton.Secondary,
            )
            draw(scene)
            assertEquals(listOf(true), consumed)
        } finally {
            scene.close()
        }
    }

    private fun draw(scene: ImageComposeScene) = repeat(3) {
        uiThread.runTasks()
        scene.render(it * 16_000_000L).close()
    }

    private fun newScene(): ImageComposeScene = try {
        ImageComposeScene(100, 100, Density(1f), uiThread)
    } catch (e: LinkageError) {
        val missing = NativeLibraryFailure().missingBecauseOf(e) ?: throw e
        throw AssumptionViolatedException("skiko cannot load its native library, so nothing can be drawn: $missing", e)
    }
}
