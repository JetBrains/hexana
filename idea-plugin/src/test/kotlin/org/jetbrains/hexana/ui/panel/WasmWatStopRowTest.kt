package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.intellij.testFramework.UsefulTestCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.document.io.toCommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.providers.format.RenderedRow
import org.jetbrains.hexana.providers.format.WasmHexanaWatRenderer
import org.jetbrains.hexana.providers.format.WasmParsedBinary
import org.jetbrains.hexana.providers.format.WasmSectionKinds
import org.jetbrains.hexana.providers.format.buildWasmChunkTree
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/** The debugger stops at a byte offset, and the WAT view has to show the row of exactly that instruction. */
class WasmWatStopRowTest : UsefulTestCase() {

    /** One function of [nops] times `nop`, which starts at [firstNop]. */
    private class Module(nops: Int) {
        private val body = ByteArray(nops) { 0x01 } + 0x0B
        private val entry = leb(1 + body.size) + 0x00 + body
        private val bytes = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00) +
            byteArrayOf(0x01, 0x04, 0x01, 0x60, 0x00, 0x00) + // type 0: func
            byteArrayOf(0x03, 0x02, 0x01, 0x00) + // function 0 has type 0
            byteArrayOf(0x0A) + leb(1 + entry.size) + 0x01 + entry
        val firstNop = (bytes.size - body.size).toLong()

        private val snapshot = binaryDocumentOf(bytes.toCommonByteBuffer()).snapshot()
        val provider = WasmBinaryProvider(snapshot.toCommonByteBuffer())
        private val parsed = WasmParsedBinary.fromProvider(provider, snapshot)
        val tree = buildWasmChunkTree(parsed)
        val chunks = (0 until tree.totalChunks).map { tree.chunkAt(it) }
        val code = chunks.filterIsInstance<BinaryChunk.Element>().single { it.kind == WasmSectionKinds.CODE }
        val rows: List<RenderedRow> = WasmHexanaWatRenderer(parsed).renderRows(snapshot, code)

        private fun leb(value: Int): ByteArray =
            if (value < 0x80) byteArrayOf(value.toByte()) else byteArrayOf((value and 0x7F or 0x80).toByte(), (value shr 7).toByte())
    }

    fun testRowIndex_isTheRowOfTheInstruction() {
        val module = Module(nops = 5)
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
        val rows = Module(nops = 5).rows
        assertEquals(0, watRowTop(rows, 0, rows.size * 10))
        assertEquals(30, watRowTop(rows, 3, rows.size * 10))
        assertEquals(0, watRowTop(emptyList(), 0, 100))
    }

    fun testSmallFunction_scrollsInsideItsItem() = assertRowIsShown(nops = 100, hasItemPerRow = false)

    fun testBigFunction_scrollsToItsRow() = assertRowIsShown(nops = 1_000, hasItemPerRow = true)

    /** Stops at the instruction in the middle and expects its row a quarter of the viewport below the top. */
    private fun assertRowIsShown(nops: Int, hasItemPerRow: Boolean) {
        val module = Module(nops)
        val codeId = module.code.id
        val listState = LazyListState()
        val history = NavHistoryState()
        val uiThread = QueueDispatcher()
        val folded = mutableStateOf(setOf(module.chunks.last { it is BinaryChunk.SectionHeader }.id))
        val scene = ImageComposeScene(100, VIEWPORT, Density(1f), uiThread)
        try {
            scene.setContent {
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    for (chunk in module.chunks) when {
                        chunk.id != codeId -> item(key = chunk.id) { Row() }
                        codeSectionOf(module) in folded.value -> Unit
                        hasItemPerRow -> items(module.rows.size, key = { bigFuncRowKey(codeId, it) }) { Row() }
                        else -> item(key = chunk.id) { Column { repeat(module.rows.size) { Row() } } }
                    }
                }
            }
            val navigator = WasmWatNavigator(
                module.tree, module.provider, listState, folded, mutableStateMapOf(),
                CoroutineScope(uiThread + Job()), history,
                itemCountForChunk = { if (it == codeId && hasItemPerRow) module.rows.size else 1 },
                rowsOf = { module.rows },
            )
            val offset = module.firstNop + nops / 2
            // Before the first frame, as when the stop opens the file.
            assertTrue(navigator.gotoOffset(offset))
            repeat(20) {
                uiThread.runTasks()
                scene.render(it * 16_000_000L).close()
            }

            val rowIdx = watRowIndexAt(module.rows, offset)!!
            val key: Any = if (hasItemPerRow) bigFuncRowKey(codeId, rowIdx) else codeId
            val visible = listState.layoutInfo.visibleItemsInfo
            val item = visible.singleOrNull { it.key == key }
                ?: error("no $key, first item ${listState.firstVisibleItemIndex}, visible ${visible.map { it.key }}")
            val rowTop = item.offset + if (hasItemPerRow) 0 else rowIdx * ROW
            assertEquals(VIEWPORT / 4, rowTop)
            assertNull("a stop is not a navigation step", history.current)
            assertFalse(navigator.gotoOffset(1_000_000))
        } finally {
            scene.close()
        }
    }

    private fun codeSectionOf(module: Module) = module.chunks.last { it is BinaryChunk.SectionHeader }.id

    @androidx.compose.runtime.Composable
    private fun Row() = Box(Modifier.fillMaxWidth().height(ROW.dp))

    /** Runs coroutines between two frames, as the UI thread does. */
    private class QueueDispatcher : CoroutineDispatcher() {
        private val tasks = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks += block
        }

        fun runTasks() = generateSequence(tasks::poll).forEach(Runnable::run)
    }

    private companion object {
        const val ROW = 10
        const val VIEWPORT = 200
    }
}
