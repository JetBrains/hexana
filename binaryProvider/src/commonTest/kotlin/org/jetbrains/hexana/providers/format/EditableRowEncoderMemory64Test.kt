package org.jetbrains.hexana.providers.format

import kotlin.io.encoding.Base64
import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.document.journal.JournalOp
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.wasm.opcodes.OpCodes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * WAT row editing round-trips memory64 / multi-memory memargs.
 *
 * (a) For every editable load/store row of [Memory64Fixtures.MEMARG] function 0, the rendered text re-encodes to the
 *     original bytes, including the memidx flag (`i64.store 1 offset=8` = `37 43 01 08`) and the 5-byte offset
 *     (`i32.load offset=4294967301` = `28 02 85 80 80 80 10`).
 * (b) Same on the hand-written 10-byte offset (2^64-1).
 * (c) The prefixed-opcode length for the atomic and SIMD memargs with memidx 1 is the real encoded length
 *     (the shared helper itself is covered by [MemArgByteLengthTest]).
 * (d) An `offset=` above 2^32-1 is accepted only for a memory known to be 64-bit.
 *
 * `memory.size` / `memory.grow` are not in [EditableRows.isEditable] and are excluded.
 */
class EditableRowEncoderMemory64Test {

    private fun memoryRows(bytes: ByteArray): List<EditableRowInfo> =
        memory64Rows(memory64Parsed(bytes), WasmSectionKinds.CODE)
            .mapNotNull { it.editable }
            .filter { it.kind == EditableRowInfo.Kind.OPCODE }
            .filter { it.op is OpCodes.Memory.i32.Load || it.op is OpCodes.Memory.i64.Store }

    private fun assertRoundTrip(bytes: ByteArray, info: EditableRowInfo, expectedLength: Int) {
        assertEquals(expectedLength, info.opEncodedLength, "encoded length of '${info.watText}' at ${info.opStart}")
        val original = bytes.copyOfRange(info.opStart.toInt(), info.opStart.toInt() + expectedLength)
        val result = EditableRowEncoder.encode(
            op = assertNotNull(info.op),
            opStartOffset = info.opStart,
            opEncodedLength = info.opEncodedLength,
            text = info.watText,
            memory64 = info.memory64,
        )
        val ok = assertIs<RowEncodeResult.Success>(result, "'${info.watText}' did not re-encode: $result")
        val replace = assertIs<JournalOp.Replace>(ok.ops.single())
        assertContentEquals(original, Base64.decode(replace.data), "'${info.watText}' must re-encode to its own bytes")
    }

    @Test
    fun `editable memarg rows of the memarg fixture round-trip to their bytes`() {
        val rows = memoryRows(Memory64Fixtures.MEMARG).associateBy { it.opStart }
        assertEquals(setOf(32L, 44L), rows.keys, "expected the i32.load at 32 and the i64.store at 44")

        val load = rows.getValue(32L)
        assertEquals("i32.load offset=4294967301", load.watText)
        assertRoundTrip(Memory64Fixtures.MEMARG, load, expectedLength = 7)

        val store = rows.getValue(44L)
        assertEquals("i64.store 1 offset=8", store.watText)
        assertRoundTrip(Memory64Fixtures.MEMARG, store, expectedLength = 4)
    }

    @Test
    fun `10-byte offset round-trips`() {
        val load = memoryRows(Memory64Fixtures.MAX_OFFSET_MODULE).single()
        assertEquals(30L, load.opStart)
        assertEquals("i32.load offset=18446744073709551615", load.watText)
        assertRoundTrip(Memory64Fixtures.MAX_OFFSET_MODULE, load, expectedLength = 12)
    }

    @Test
    fun `typed memidx and u64 offset text encodes`() {
        // `i32.load 1 offset=0x100000005` → 28 42 01 85 80 80 80 10 (align 2 | 0x40, memidx 1, 5-byte offset).
        val result = EditableRowEncoder.encode(
            op = OpCodes.Memory.i32.Load(org.jetbrains.hexana.wasm.opcodes.MemArg(2, 0)),
            opStartOffset = 0L,
            opEncodedLength = 8,
            text = "i32.load 1 offset=0x100000005",
            memory64 = listOf(false, true),
        )
        val ok = assertIs<RowEncodeResult.Success>(result, "encode failed: $result")
        val replace = assertIs<JournalOp.Replace>(ok.ops.single())
        val expected = byteArrayOf(0x28, 0x42, 0x01, 0x85.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10)
        assertContentEquals(expected, Base64.decode(replace.data))
    }

    @Test
    fun `atomic and simd memargs with memidx have their real length`() {
        val source = binaryDocumentOf(Memory64Fixtures.MEMARG.toCommonByteBuffer()).byteSource()
        // i32.atomic.load 1 offset=8 at 50: fe 10 42 01 08
        assertEquals(5, prefixedOpcodeLength(0xFE, source, 50L))
        // v128.load 1 offset=16 at 58: fd 00 44 01 10
        assertEquals(5, prefixedOpcodeLength(0xFD, source, 58L))
    }

    /** Encodes [text] in place of a 2-byte row; the cascade context allows any encoded length. */
    private fun encodeRow(text: String, memory64: List<Boolean>): RowEncodeResult = EditableRowEncoder.encode(
        op = OpCodes.Memory.i32.Load(org.jetbrains.hexana.wasm.opcodes.MemArg(2, 0)),
        opStartOffset = 30L,
        opEncodedLength = 2,
        text = text,
        cascade = CASCADE,
        memory64 = memory64,
    )

    private fun assertRowBytes(text: String, memory64: List<Boolean>, vararg expected: Int) {
        val ok = assertIs<RowEncodeResult.Success>(encodeRow(text, memory64), "'$text' must encode")
        val row = assertIs<JournalOp.Replace>(ok.ops.first())
        assertContentEquals(ByteArray(expected.size) { expected[it].toByte() }, Base64.decode(row.data), text)
    }

    private fun assertOffsetRejected(result: RowEncodeResult, text: String) {
        val err = assertIs<RowEncodeResult.Error>(result, "'$text' must be rejected")
        assertTrue("offset" in err.message && "out of range" in err.message, "message: ${err.message}")
        assertEquals(false, err.requiresCascade, "an invalid offset must not be retried as a length change")
    }

    @Test
    fun `offset on a 32-bit memory is limited to u32`() {
        val memory64 = listOf(false)
        assertRowBytes("i32.load offset=4294967295", memory64, 0x28, 0x02, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)
        for (offset in listOf("4294967296", "0x100000000", "4294967301", "18446744073709551615")) {
            val text = "i32.load offset=$offset"
            assertOffsetRejected(encodeRow(text, memory64), text)
        }
    }

    @Test
    fun `offset on a 64-bit memory may exceed u32`() {
        val memory64 = listOf(true)
        assertRowBytes("i32.load offset=4294967295", memory64, 0x28, 0x02, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)
        assertRowBytes("i32.load offset=4294967296", memory64, 0x28, 0x02, 0x80, 0x80, 0x80, 0x80, 0x10)
    }

    @Test
    fun `offset range follows imported and defined memories`() {
        val memory64 = memory64Rows(memory64Parsed(Memory64Fixtures.IMPORTED), WasmSectionKinds.CODE)
            .firstNotNullOf { it.editable }.memory64
        assertEquals(listOf(true, false, false, true), memory64)

        assertRowBytes("i64.store offset=4294967296", memory64, 0x37, 0x03, 0x80, 0x80, 0x80, 0x80, 0x10)
        assertRowBytes("i64.store 3 offset=4294967296", memory64, 0x37, 0x43, 0x03, 0x80, 0x80, 0x80, 0x80, 0x10)
        for (memIdx in 1..2) {
            assertRowBytes("i64.store $memIdx offset=4294967295", memory64, 0x37, 0x43, memIdx, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)
            val text = "i64.store $memIdx offset=4294967296"
            assertOffsetRejected(encodeRow(text, memory64), text)
        }
    }

    @Test
    fun `offset on a memory of unknown address type is limited to u32`() {
        // No address types at all, then an index past the known memories.
        assertRowBytes("i32.load offset=4294967295", emptyList(), 0x28, 0x02, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)
        assertOffsetRejected(encodeRow("i32.load offset=4294967296", emptyList()), "i32.load offset=4294967296")
        assertOffsetRejected(encodeRow("i32.load 1 offset=4294967296", listOf(true)), "i32.load 1 offset=4294967296")
    }

    @Test
    fun `defined memories have no known index after an undecodable import`() {
        // Extern kind 0x7F for the import of memory 1 (the byte at 0x2F) leaves only memory 0 known.
        val bytes = Memory64Fixtures.IMPORTED.copyOf().also { it[0x2F] = 0x7F }
        val memory64 = memory64Rows(memory64Parsed(bytes), WasmSectionKinds.CODE).firstNotNullOf { it.editable }.memory64
        assertEquals(listOf(true), memory64)
    }

    @Test
    fun `inserted and appended rows check the offset range`() {
        val parsed = memory64Parsed(Memory64Fixtures.IMPORTED)
        val chunk = memory64Elements(parsed).single { it.kind == WasmSectionKinds.CODE }
        val info = memory64Rows(parsed, WasmSectionKinds.CODE).firstNotNullOf { it.editable }

        fun insert(text: String) =
            EditableRowEncoder.encodeInsert(info.opStart, text, cascade = info.cascade, memory64 = info.memory64)

        fun append(text: String) = EditableRowEncoder.encodeAppendFunctionEditFromText(
            provider = WasmBinaryProvider(Memory64Fixtures.IMPORTED.toCommonByteBuffer()),
            chunk = chunk,
            rowStart = info.opStart,
            oldRowLength = 0,
            text = text,
            memory64 = info.memory64,
        )

        for (encode in listOf(::insert, ::append)) {
            assertIs<RowEncodeResult.Success>(encode("i32.load 3 offset=4294967296"))
            assertOffsetRejected(encode("i32.load 2 offset=4294967296"), "i32.load 2 offset=4294967296")
        }
    }

    private companion object {
        val CASCADE = CascadeContext(
            funcSizePrefixStart = 20L,
            funcSizePrefixLength = 1,
            currentBodyLength = 20L,
            sectionSizePrefixStart = 18L,
            sectionSizePrefixLength = 1,
            currentSectionLength = 22L,
        )
    }
}
