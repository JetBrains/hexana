package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.jetbrains.hexana.ui.panel.WatStopScenario.Companion.ROW
import org.jetbrains.hexana.ui.panel.WatStopScenario.Companion.VIEWPORT
import org.junit.AssumptionViolatedException
import org.junit.Test

/**
 * The scenario of [WasmWatStopRowTest] with the real `LazyColumn`. Drawing needs the native library of skiko, which on
 * Linux needs OpenGL. The test is skipped where that library cannot be loaded.
 */
class WasmWatStopRowDrawnTest {

    @Test
    fun smallFunction_scrollsInsideItsItem() = assertRowIsShown(nops = 100, hasItemPerRow = false)

    @Test
    fun bigFunction_scrollsToItsRow() = assertRowIsShown(nops = 1_000, hasItemPerRow = true)

    private fun assertRowIsShown(nops: Int, hasItemPerRow: Boolean) {
        val scenario = WatStopScenario(nops, hasItemPerRow)
        val listState = LazyListState()
        val scene = newScene(scenario)
        try {
            scene.setContent {
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    for ((key, rows) in scenario.items()) {
                        item(key = key) { Box(Modifier.fillMaxWidth().height((rows * ROW).dp)) }
                    }
                }
            }
            scenario.assertRowIsShown(LazyWatList(listState)) { scene.render(it * 16_000_000L).close() }
        } finally {
            scene.close()
        }
    }

    private fun newScene(scenario: WatStopScenario): ImageComposeScene = try {
        ImageComposeScene(100, VIEWPORT, Density(1f), scenario.uiThread)
    } catch (e: LinkageError) {
        // The first attempt fails with the cause. Later ones only say that the class could not be initialized.
        val causes = generateSequence<Throwable>(e) { it.cause }.toList()
        if (causes.none { "skiko" in it.toString() || "org.jetbrains.skia" in it.toString() }) throw e
        val reason = "skiko cannot load its native library, so nothing can be drawn: ${causes.last()}"
        println("[WasmWatStopRowDrawnTest] SKIPPED: $reason")
        throw AssumptionViolatedException(reason, e)
    }
}
