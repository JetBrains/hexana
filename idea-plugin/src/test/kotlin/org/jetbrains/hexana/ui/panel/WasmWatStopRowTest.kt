package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.IntSize
import com.intellij.testFramework.UsefulTestCase
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.hexana.ui.panel.WatStopScenario.Companion.ROW
import org.jetbrains.hexana.ui.panel.WatStopScenario.Companion.VIEWPORT

/**
 * The debugger stops at a byte offset, and the WAT view has to show the row of exactly that instruction. Needs no native
 * library. [WasmWatStopRowDrawnTest] checks the same with a real `LazyColumn`.
 */
class WasmWatStopRowTest : UsefulTestCase() {

    fun testRowIndex_isTheRowOfTheInstruction() {
        val module = WatModule(nops = 5)
        for (offset in module.firstNop until module.firstNop + 5) {
            val index = watRowIndexAt(module.rows, offset)!!
            assertEquals(offset, watRowByteOffset(module.rows[index]))
        }
        val last = watRowIndexAt(module.rows, module.firstNop + 1_000)!!
        assertEquals("an unknown offset gives the row before it", module.rows.indexOfLast { watRowByteOffset(it) != null }, last)
        assertNull(watRowIndexAt(module.rows, 0))
        assertNull(watRowIndexAt(emptyList(), 0))
    }

    fun testRowTop() {
        val rows = WatModule(nops = 5).rows
        assertEquals(0, watRowTop(rows, 0, rows.size * 10))
        assertEquals(30, watRowTop(rows, 3, rows.size * 10))
        assertEquals(0, watRowTop(emptyList(), 0, 100))
    }

    fun testSmallFunction_scrollsInsideItsItem() = assertRowIsShown(nops = 100, hasItemPerRow = false)

    fun testBigFunction_scrollsToItsRow() = assertRowIsShown(nops = 1_000, hasItemPerRow = true)

    private fun assertRowIsShown(nops: Int, hasItemPerRow: Boolean) {
        val scenario = WatStopScenario(nops, hasItemPerRow)
        val list = LaidOutList(scenario::items)
        scenario.assertRowIsShown(list) { list.frame() }
    }

    /**
     * Lays out [items] like a `LazyColumn`: it has no layout before the first [frame], new items appear with the next one,
     * and it does not scroll past either end.
     */
    private class LaidOutList(private val items: () -> List<Pair<Any, Int>>) : WatList {
        private class Item(override val index: Int, override val key: Any, override val offset: Int, override val size: Int) :
            LazyListItemInfo

        private class Layout(override val visibleItemsInfo: List<Item>, override val totalItemsCount: Int) : LazyListLayoutInfo {
            override val viewportStartOffset = 0
            override val viewportEndOffset = if (totalItemsCount == 0) 0 else VIEWPORT
            override val viewportSize = IntSize(100, viewportEndOffset)
            override val orientation = Orientation.Vertical
        }

        override var layoutInfo: Layout by mutableStateOf(Layout(emptyList(), 0))
            private set
        private val firstFrame = CompletableDeferred<Unit>()
        private var composed = emptyList<Pair<Any, Int>>()
        private var scrolled = 0

        override suspend fun scrollToItem(index: Int, scrollOffset: Int) {
            firstFrame.await()
            scrolled = composed.take(index).sumOf { it.second * ROW } + scrollOffset
            layOut()
        }

        fun frame() {
            composed = items()
            layOut()
            Snapshot.sendApplyNotifications()
            firstFrame.complete(Unit)
        }

        private fun layOut() {
            scrolled = scrolled.coerceIn(0, maxOf(0, composed.sumOf { it.second * ROW } - VIEWPORT))
            var top = -scrolled
            val all = composed.mapIndexed { index, (key, rows) -> Item(index, key, top, rows * ROW).also { top += it.size } }
            layoutInfo = Layout(all.filter { it.offset < VIEWPORT && it.offset + it.size > 0 }, all.size)
        }
    }
}
