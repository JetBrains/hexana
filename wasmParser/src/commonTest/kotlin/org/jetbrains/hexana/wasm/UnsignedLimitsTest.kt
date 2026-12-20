package org.jetbrains.hexana.wasm

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.sections.StandardTypesParser
import org.jetbrains.hexana.wasm.sections.WasmFixedI32Limits
import org.jetbrains.hexana.wasm.sections.WasmLimits
import org.jetbrains.hexana.wasm.sections.WasmMemType
import org.jetbrains.hexana.wasm.sections.WasmOpenI32Limits
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmTableExternalType
import org.jetbrains.hexana.wasm.sections.importRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * 32-bit table and memory limits are u32 values (core spec 5.3.9). Bounds of 2^31 and above must decode
 * as non-negative `Long` values in `0..4294967295`, for imported and defined tables and memories.
 *
 * Expected values are compared as `Any?` on purpose: the bounds of the i32 limits classes are `Long`, so an
 * `Int` bound fails the comparison even when its numeric value matches.
 */
class UnsignedLimitsTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * `(module (import "env" "t" (table 1 <max> funcref)) (import "env" "m" (memory 1)))`, built with the
         * embedded `wat2wasm`:
         * ```
         * 0x00 00 61 73 6d 01 00 00 00     header
         * 0x08 02 19 02                    import section, 25 bytes, 2 entries
         * 0x0b 03 "env" 01 "t" 01 70 01 01 <max as 5-byte u32 LEB>   table funcref, flags 01, min 1
         * 0x1a 03 "env" 01 "m" 02 00 01    memory, flags 00, min 1
         * ```
         */
        fun importsWithTableMax(maxLeb: String): ByteArray =
            hex("0061736d01000000 021902 03656e7601740170 0101 $maxLeb 03656e76016d020001")

        const val MAX_FFFFFFFF = "ffffffff0f"
        const val MAX_80000000 = "8080808008"
        const val MAX_7FFFFFFF = "ffffffff07"

        /**
         * `(module (table 0x80000000 0xffffffff funcref))`, built with the embedded `wat2wasm`:
         * ```
         * 0x08 04 0d 01                    table section, 13 bytes, 1 entry
         * 0x0b 70 01 80 80 80 80 08 ff ff ff ff 0f
         * ```
         */
        val definedTable: ByteArray = hex("0061736d01000000 040d01 70 01 8080808008 ffffffff0f")

        /**
         * `(module (memory 0 0xffffffff))`, hand-assembled: a memory maximum above 65536 pages fails validation,
         * but it is decodable and the decoder must not reject it.
         * ```
         * 0x08 05 08 01                    memory section, 8 bytes, 1 entry
         * 0x0b 01 00 ff ff ff ff 0f        flags 01, min 0, max 0xffffffff
         * ```
         */
        val definedMemory: ByteArray = hex("0061736d01000000 050801 01 00 ffffffff0f")

        /** A core `import` as it appears in a component's core module type declaration: `"env" "t" (table 1 0xffffffff funcref)`. */
        val coreImportDeclaration: ByteArray = hex("03656e76 0174 01 70 01 01 ffffffff0f")

        fun bytes(s: String): ByteArray = hex(s)
    }

    private fun limitsOf(hexBytes: String): WasmLimits<*> {
        val buffer = Fixtures.bytes(hexBytes).toCommonByteBuffer()
        return with(StandardTypesParser) { buffer.limits() }
    }

    private fun parseModule(bytes: ByteArray): Pair<WasmModule, org.jetbrains.hexana.io.CommonByteBuffer> {
        val buffer = bytes.toCommonByteBuffer()
        val module = assertIs<WasmModule>(assertIs<WasmParseSuccess>(WasmParser().parse(buffer.duplicate())).wasmModule)
        return module to buffer
    }

    // T1
    @Test
    fun `i32 limits decode boundary values`() {
        val cases = listOf(
            "ffffffff07" to 2147483647L,
            "8080808008" to 2147483648L,
            "ffffffff0f" to 4294967295L,
        )
        for ((maxLeb, expected) in cases) {
            val limits = assertIs<WasmFixedI32Limits>(limitsOf("01 00 $maxLeb"), "max $maxLeb")
            assertEquals<Any?>(0L, limits.min, "min for max $maxLeb")
            assertEquals<Any?>(expected, limits.max, "max $maxLeb")
        }
        val open = assertIs<WasmOpenI32Limits>(limitsOf("00 ffffffff0f"))
        assertEquals<Any?>(4294967295L, open.min)
        assertNull(open.max)
    }

    // T2
    @Test
    fun `u32 above 32 bits is still rejected`() {
        assertFailsWith<WasmParseException> { limitsOf("01 00 ffffffff1f") }
        assertFailsWith<WasmParseException> { limitsOf("00 ffffffff1f") }
    }

    // T3
    @Test
    fun `imports with u32 max keep both records`() {
        val cases = listOf(
            Fixtures.MAX_FFFFFFFF to 4294967295L,
            Fixtures.MAX_80000000 to 2147483648L,
            Fixtures.MAX_7FFFFFFF to 2147483647L,
        )
        for ((maxLeb, expectedMax) in cases) {
            val (module, buffer) = parseModule(Fixtures.importsWithTableMax(maxLeb))
            val (records, failure) = with(module.importSection!!) { buffer.duplicate().getImportRecordsPartial() }
            assertNull(failure, "no failure offset for table max $maxLeb")
            assertEquals(listOf("t", "m"), records.map { it.name }, "both imports for table max $maxLeb")

            val table = assertIs<WasmTableExternalType>(records[0].type)
            val tableLimits = assertIs<WasmFixedI32Limits>(table.limits)
            assertEquals<Any?>(1L, tableLimits.min)
            assertEquals<Any?>(expectedMax, tableLimits.max)

            val memory = assertIs<WasmMemType>(records[1].type)
            val memoryLimits = assertIs<WasmOpenI32Limits>(memory.limits)
            assertEquals<Any?>(1L, memoryLimits.min)
        }
    }

    // T4
    @Test
    fun `defined table and memory with u32 bounds`() {
        val (tableModule, tableBuffer) = parseModule(Fixtures.definedTable)
        val tables = with(tableModule.tableSection!!) { tableBuffer.duplicate().scanTablePartial() }
        assertNull(tables.second, "table section decodes fully")
        val tableLimits = assertIs<WasmFixedI32Limits>(tables.first.single().tableType.limits)
        assertEquals<Any?>(2147483648L, tableLimits.min)
        assertEquals<Any?>(4294967295L, tableLimits.max)

        val (memoryModule, memoryBuffer) = parseModule(Fixtures.definedMemory)
        val memories = with(memoryModule.memorySection!!) { memoryBuffer.duplicate().scanPartial() }
        assertNull(memories.second, "memory section decodes fully")
        val memoryLimits = assertIs<WasmFixedI32Limits>(memories.first.single().limits)
        assertEquals<Any?>(0L, memoryLimits.min)
        assertEquals<Any?>(4294967295L, memoryLimits.max)
    }

    /**
     * T5. A component's core module type declares its imports with the same `importRecord()` decoder as a
     * core import section. This decodes the declaration body directly: the component core-type framing
     * around it (`componentCoreType` / `componentCoreModuleType`) is not exercised here.
     */
    @Test
    fun `component core import declaration with u32 table max`() {
        val buffer = Fixtures.coreImportDeclaration.toCommonByteBuffer()
        val record = buffer.importRecord()
        assertEquals("env", record.prefix)
        assertEquals("t", record.name)
        val limits = assertIs<WasmFixedI32Limits>(assertIs<WasmTableExternalType>(record.type).limits)
        assertEquals<Any?>(1L, limits.min)
        assertEquals<Any?>(4294967295L, limits.max)
        assertEquals(Fixtures.coreImportDeclaration.size, record.size)
    }
}
