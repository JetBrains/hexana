package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.document.format.RenderTokenKind
import org.jetbrains.hexana.document.io.toCommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The offset of an instruction row is where a breakpoint set on that row goes, so it must be the exact file offset.
 * Instructions without operands (`nop`, `loop`, `drop`) have no offset of their own and depend on where the renderer
 * thinks the body starts.
 */
class WasmRowOffsetsTest {

    @Test
    fun function_without_locals() = assertBodyOffsets(locals = bytes(0x00))

    @Test
    fun function_with_one_group_of_locals() = assertBodyOffsets(locals = bytes(0x01, 0x02, 0x7F))

    @Test
    fun function_with_two_groups_of_locals() = assertBodyOffsets(locals = bytes(0x02, 0x01, 0x7F, 0x02, 0x7E))

    @Test
    fun function_with_a_size_of_two_bytes() = assertBodyOffsets(locals = bytes(0x00), trailingNops = 130)

    /** An endless loop that calls two functions. A breakpoint on its `nop` at 0x38 was sent to LLDB as 0x37. */
    @Test
    fun nop_rows_of_the_repro_loop_module() {
        val functions = instructionRows(REPRO_LOOP.hexToByteArray())

        assertEquals(3, functions.size)
        assertEquals(listOf(0x38L), functions[0].filter { it.second == "nop" }.map { it.first }, "function 0")
        assertEquals(listOf(0x5CL), functions[2].filter { it.second == "nop" }.map { it.first }, "function 2")
        assertEquals(listOf(0x5DL), functions[2].filter { it.second.startsWith("loop") }.map { it.first }, "loop in function 2")
        assertEquals(listOf(0x5FL, 0x63L), functions[2].filter { it.second.startsWith("call") }.map { it.first }, "calls in function 2")
    }

    /** The body is `nop loop nop i32.const 5 drop end`, then [trailingNops] times `nop`, then `end`. */
    private fun assertBodyOffsets(locals: ByteArray, trailingNops: Int = 0) {
        val body = bytes(0x01, 0x03, 0x40, 0x01, 0x41, 0x05, 0x1A, 0x0B) + ByteArray(trailingNops) { 0x01 } + bytes(0x0B)
        val entrySize = locals.size + body.size
        val codeEntry = leb(entrySize) + locals + body
        val module = bytes(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00) +
            bytes(0x01, 0x04, 0x01, 0x60, 0x00, 0x00) + // type 0: func
            bytes(0x03, 0x02, 0x01, 0x00) + // function 0 has type 0
            bytes(0x0A) + leb(1 + codeEntry.size) + bytes(0x01) + codeEntry
        val start = (module.size - body.size).toLong()

        val expected = listOf(
            start to "nop",
            start + 1 to "loop",
            start + 3 to "nop",
            start + 4 to "i32.const",
            start + 6 to "drop",
        ) + List(trailingNops) { start + 8 + it to "nop" }
        val actual = instructionRows(module).single()
            .map { (offset, text) -> offset to text.takeWhile { !it.isWhitespace() } }
            .filter { it.second in setOf("nop", "loop", "i32.const", "drop") }
        assertEquals(expected, actual)
    }

    /** Offset and text of each row that has an offset, by function. */
    private fun instructionRows(module: ByteArray): List<List<Pair<Long?, String>>> {
        val snapshot = binaryDocumentOf(module.toCommonByteBuffer()).snapshot()
        val parsed = WasmParsedBinary.fromProvider(WasmBinaryProvider(snapshot.toCommonByteBuffer()), snapshot)
        val renderer = WasmHexanaWatRenderer(parsed)
        val tree = buildWasmChunkTree(parsed)
        return (0 until tree.totalChunks)
            .map { tree.chunkAt(it) }
            .filterIsInstance<BinaryChunk.Element>()
            .filter { it.kind == WasmSectionKinds.CODE }
            .map { chunk ->
                renderer.renderRows(parsed.snapshot, chunk).map { row ->
                    val offset = row.tokens.firstOrNull { it.kind == RenderTokenKind.OFFSET_ANNOTATION }?.sourceOffset
                    val gutter = setOf(RenderTokenKind.OFFSET_ANNOTATION, RenderTokenKind.RAW_BYTES)
                    val text = row.tokens.filter { it.kind !in gutter }.joinToString("") { it.text }
                    offset to text.trim()
                }
            }
    }

    private fun leb(value: Int): ByteArray =
        if (value < 0x80) bytes(value) else bytes(value and 0x7F or 0x80, value shr 7)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun String.hexToByteArray(): ByteArray =
        split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val REPRO_LOOP = """
            00 61 73 6d 01 00 00 00 01 09 02 60 01 7f 01 7f
            60 00 00 03 04 03 00 01 01 05 03 01 00 01 07 13
            02 06 6d 65 6d 6f 72 79 02 00 06 5f 73 74 61 72
            74 00 02 0a 36 03 08 00 01 20 00 41 01 6a 0b 18
            01 01 7f 41 80 84 af df 00 21 00 03 40 20 00 41
            01 6b 22 00 0d 00 0b 0b 12 01 01 7f 01 03 40 10
            01 20 00 10 00 21 00 0c 00 0b 0b 00 3d 04 6e 61
            6d 65 01 0d 02 00 04 74 69 63 6b 01 04 73 70 69
            6e 02 10 03 00 01 00 01 6e 01 01 00 01 69 02 01
            00 01 6e 03 15 02 01 01 00 05 61 67 61 69 6e 02
            01 00 07 66 6f 72 65 76 65 72
        """
    }
}
