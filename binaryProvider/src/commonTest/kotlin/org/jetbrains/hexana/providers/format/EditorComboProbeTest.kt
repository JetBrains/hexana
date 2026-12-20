package org.jetbrains.hexana.providers.format

import kotlin.io.encoding.Base64
import org.jetbrains.hexana.document.journal.JournalOp
import org.jetbrains.hexana.wasm.opcodes.OpCodes
import org.jetbrains.hexana.wasm.sections.WasmFixedI32Limits
import org.jetbrains.hexana.wasm.sections.WasmFixedI64Limits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * u32 limits and memory64 together in the row editor. The module imports a table with max 0xFFFFFFFF (u32, above
 * 2^31) before its memory, so the import must not drop out of the parse. An `offset=` above 4 GiB is then accepted
 * on a memory64 memory and rejected on a 32-bit one.
 */
class EditorComboProbeTest {
    private fun hex(s: String): ByteArray =
        s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun module(memFlags: String) = hex(
        "0061736d01000000 0104 01600000 0210 01 03656e76 0174 01 70 01 01 ffffffff0f" +
            "0302 0100 0503 01 $memFlags 01 0a0a 01 08 00 4200 290300 1a 0b",
    )

    private fun edit(bytes: ByteArray): Pair<EditableRowInfo, RowEncodeResult> {
        val rows = memory64Rows(memory64Parsed(bytes), WasmSectionKinds.CODE).mapNotNull { it.editable }
        val info = rows.single { it.op is OpCodes.Memory.i64.Load }
        return info to EditableRowEncoder.encode(
            op = info.op!!, opStartOffset = info.opStart, opEncodedLength = info.opEncodedLength,
            text = "i64.load offset=4294967296", localCount = info.localCount, cascade = info.cascade, memory64 = info.memory64,
        )
    }

    @Test
    fun `64-bit offset accepted after an import with u32 max`() {
        val bytes = module("04")
        val (info, result) = edit(bytes)
        assertEquals(listOf(true), info.memory64)
        val ok = assertIs<RowEncodeResult.Success>(result, "$result")
        val out = bytes.toMutableList()
        for (op in ok.ops) {
            val (start, end, data) = when (op) {
                is JournalOp.Replace -> Triple(op.start.toInt(), op.end.toInt(), Base64.decode(op.data))
                is JournalOp.Insert -> Triple(op.offset.toInt(), op.offset.toInt(), Base64.decode(op.data))
                is JournalOp.Delete -> Triple(op.start.toInt(), op.end.toInt(), ByteArray(0))
            }
            repeat(end - start) { out.removeAt(start) }
            out.addAll(start, data.toList())
        }
        val expected = hex(
            "0061736d01000000 0104 01600000 0210 01 03656e76 0174 01 70 01 01 ffffffff0f" +
                "0302 0100 0503 01 04 01 0a0e 01 0c 00 4200 2903 8080808010 1a 0b",
        )
        assertContentEquals(expected, out.toByteArray())
        val load = memory64FunctionOps(out.toByteArray()).filterIsInstance<OpCodes.Memory.i64.Load>().single()
        assertEquals(4294967296L, load.value.offset)
    }

    @Test
    fun `64-bit offset still rejected for a 32-bit memory after the same import`() {
        val (info, result) = edit(module("00"))
        assertEquals(listOf(false), info.memory64)
        assertIs<RowEncodeResult.Error>(result)
    }

    @Test
    fun `limits text`() {
        assertEquals("1 4294967295", watLimitsText(WasmFixedI32Limits(1, 0xFFFF_FFFFL)))
        assertEquals("2147483648 4294967295 shared", watLimitsText(WasmFixedI32Limits(0x8000_0000L, 0xFFFF_FFFFL, true)))
        assertEquals("i64 1 18446744073709551615", watLimitsText(WasmFixedI64Limits(1, -1L)))
    }
}
