package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.wasm.WasmModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.sections.WasmFixedI32Limits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Shared consumers of 32-bit table and memory limits (WAT text, `limitsStr`, import stubs, the Imports tab)
 * must see and print u32 bounds of 2^31 and above unsigned.
 */
class WasmUnsignedLimitsConsumersTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * `(module (import "env" "t" (table 1 0xffffffff funcref)) (import "env" "m" (memory 1)))`, built with the
         * embedded `wat2wasm`:
         * ```
         * 0x08 02 19 02                                      import section, 2 entries
         * 0x0b 03 "env" 01 "t" 01 70 01 01 ff ff ff ff 0f    table funcref 1 0xffffffff
         * 0x1a 03 "env" 01 "m" 02 00 01                      memory 1
         * ```
         */
        val importedTable: ByteArray =
            hex("0061736d01000000 021902 03656e7601740170 0101 ffffffff0f 03656e76016d020001")

        /** The u32 maximum 0xffffffff as a minimal LEB128. */
        val u32MaxLeb: ByteArray = hex("ffffffff0f")
    }

    private fun provider() = WasmBinaryProvider(Fixtures.importedTable.toCommonByteBuffer())

    // T8
    @Test
    fun `core WAT text prints the u32 table maximum unsigned`() {
        val wat = generateCoreWat(provider())
        assertTrue("(import \"env\" \"t\" (table 1 4294967295 funcref))" in wat, wat)
        assertTrue("(import \"env\" \"m\" (memory 1))" in wat, wat)
    }

    // T8: limitsStr is the formatter behind the WAT text; check it on the decoded limits directly.
    @Test
    fun `limitsStr prints decoded u32 limits unsigned`() {
        val table = provider().imports.map { it.type }
            .filterIsInstance<org.jetbrains.hexana.wasm.sections.WasmTableExternalType>().single()
        assertEquals("1 4294967295", limitsStr(table.limits))
    }

    // Imports tab: it lists import names only (no limits column), so the check is that both imports are listed.
    @Test
    fun `imports tab lists both imports`() {
        val tab = assertNotNull(WasmTableTabsProvider().singleTab("Imports", provider(), TableTabsContext()))
        assertEquals(2, tab.rowCount)
        val names = (0 until tab.rowCount).map { tab.columns.first().cellProvider(it).value }
        assertEquals(listOf<Any?>("t", "m"), names)
    }

    // T9
    @Test
    fun `import stub round trips the u32 table maximum`() {
        val stub = WasmImportStubGenerator.generateStubs(Fixtures.importedTable.toCommonByteBuffer()).single()
        assertEquals("env", stub.moduleName)
        assertTrue(containsSubsequence(stub.wasmBytes, Fixtures.u32MaxLeb), "stub must encode 0xffffffff as ff ff ff ff 0f")

        val buffer = stub.wasmBytes.toCommonByteBuffer()
        val module = assertIs<WasmModule>(assertIs<WasmParseSuccess>(WasmParser().parse(buffer.duplicate())).wasmModule)
        val (tables, failure) = with(module.tableSection!!) { buffer.duplicate().scanTablePartial() }
        assertNull(failure, "stub table section must decode")
        val limits = assertIs<WasmFixedI32Limits>(tables.single().tableType.limits)
        assertEquals<Any?>(1L, limits.min)
        assertEquals<Any?>(4294967295L, limits.max)
    }

    private fun containsSubsequence(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { start -> needle.indices.all { haystack[start + it] == needle[it] } }
}
