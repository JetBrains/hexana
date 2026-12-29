package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.document.format.ChunkId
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

/** One function of [nops] times `nop`, which starts at [firstNop]. */
internal class WatModule(nops: Int) {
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

/**
 * The debugger stops at the instruction in the middle of a function of [nops] times `nop`, while the Code section is
 * folded. The list is the test's: every row is [ROW] high, and the viewport [VIEWPORT].
 */
internal class WatStopScenario(private val nops: Int, private val hasItemPerRow: Boolean) {
    private val module = WatModule(nops)
    private val codeId = module.code.id
    private val codeSectionId = module.chunks.last { it is BinaryChunk.SectionHeader }.id
    private val folded: MutableState<Set<ChunkId>> = mutableStateOf(setOf(codeSectionId))
    val uiThread = QueueDispatcher()

    /** The items the panel shows now: their keys and how many rows each one has. */
    fun items(): List<Pair<Any, Int>> = module.chunks.flatMap { chunk ->
        when {
            chunk.id != codeId -> listOf(chunk.id to 1)
            codeSectionId in folded.value -> emptyList()
            hasItemPerRow -> module.rows.indices.map { bigFuncRowKey(codeId, it) to 1 }
            else -> listOf(chunk.id to module.rows.size)
        }
    }

    /** Expects the row of the instruction a quarter of the viewport below the top. [frame] lays out [list] once. */
    fun assertRowIsShown(list: WatList, frame: (Int) -> Unit) {
        val history = NavHistoryState()
        val navigator = WasmWatNavigator(
            module.tree, module.provider, list, folded, mutableStateMapOf(),
            CoroutineScope(uiThread + Job()), history,
            itemCountForChunk = { if (it == codeId && hasItemPerRow) module.rows.size else 1 },
            rowsOf = { module.rows },
        )
        val offset = module.firstNop + nops / 2
        // Before the first frame, as when the stop opens the file.
        assertTrue(navigator.gotoOffset(offset))
        repeat(20) {
            uiThread.runTasks()
            frame(it)
        }

        val rowIdx = watRowIndexAt(module.rows, offset)!!
        val key: Any = if (hasItemPerRow) bigFuncRowKey(codeId, rowIdx) else codeId
        val visible: List<LazyListItemInfo> = list.layoutInfo.visibleItemsInfo
        val item = visible.singleOrNull { it.key == key } ?: error("no $key, visible ${visible.map { it.key }}")
        val rowTop = item.offset + if (hasItemPerRow) 0 else rowIdx * ROW
        assertEquals(VIEWPORT / 4, rowTop)
        assertNull("a stop is not a navigation step", history.current)
        assertFalse(navigator.gotoOffset(1_000_000))
    }

    companion object {
        const val ROW = 10
        const val VIEWPORT = 200
    }
}

/** Runs coroutines between two frames, as the UI thread does. */
internal class QueueDispatcher : CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks += block
    }

    fun runTasks() = generateSequence(tasks::poll).forEach(Runnable::run)
}
