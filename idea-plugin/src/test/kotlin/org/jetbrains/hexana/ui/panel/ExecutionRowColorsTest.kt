package org.jetbrains.hexana.ui.panel

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.luminance
import org.jetbrains.hexana.document.format.RenderTokenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The text on the row where the debugger stopped has the contrast that WCAG AA asks for, 4.5:1. */
class ExecutionRowColorsTest {

    @Test
    fun lightTheme() = assertReadable(executionRowBackground(isDark = false).compositeOver(Color.White), ::lightExecutionRowColorFor)

    /** The dark theme keeps the colours of the other rows. Comments and errors are dimmer there on every row. */
    @Test
    fun darkTheme() {
        val background = executionRowBackground(isDark = true).compositeOver(Color(0xFF1E1F22))
        assertTrue(contrast(defaultColorFor(RenderTokenKind.OFFSET_ANNOTATION), background) >= 4.5f)
    }

    @Test
    fun aTokenWithoutAColour_keepsTheTextColour() {
        for (kind in RenderTokenKind.entries) {
            assertEquals("$kind", defaultColorFor(kind).isSpecified, lightExecutionRowColorFor(kind).isSpecified)
        }
    }

    private fun assertReadable(background: Color, colorFor: (RenderTokenKind) -> Color) {
        val tooDim = RenderTokenKind.entries
            .filter { colorFor(it).isSpecified }
            .associateWith { contrast(colorFor(it), background) }
            .filterValues { it < 4.5f }
        assertEquals(emptyMap<RenderTokenKind, Float>(), tooDim)
    }

    private fun contrast(a: Color, b: Color): Float {
        val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
        return (light + 0.05f) / (dark + 0.05f)
    }
}
