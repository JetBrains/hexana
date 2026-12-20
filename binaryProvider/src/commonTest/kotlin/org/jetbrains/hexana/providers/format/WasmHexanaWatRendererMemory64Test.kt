package org.jetbrains.hexana.providers.format

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The IDE WAT view renders memory64 limits, the extended-const data offset,
 * and function bodies with memidx memargs without cursor desync.
 */
class WasmHexanaWatRendererMemory64Test {

    private fun allText(bytes: ByteArray): String =
        memory64Rows(memory64Parsed(bytes)).joinToString("\n") { it.text() }

    private fun assertContainsRegex(text: String, regex: String, what: String) {
        assertTrue(Regex(regex).containsMatchIn(text), "$what: /$regex/ not found in rendered WAT:\n$text")
    }

    @Test
    fun `memory and table limits carry the i64 address type, shared and pagesize`() {
        val text = allText(Memory64Fixtures.LIMITS)
        // Defined memory 1: (memory i64 1)
        assertContainsRegex(text, """\(memory(\s+\S+)?\s+i64\s+1\)""", "i64 memory without max")
        // Defined memory 3: (memory i64 1 (pagesize 1)). One spelling for all three renderers, the one
        // `wasm-tools print` uses: `(pagesize 0x1)`.
        assertContainsRegex(text, """\(memory(\s+\S+)?\s+i64\s+1\s+\(pagesize\s+0x1\)\)""", "custom page size")
        // Defined table 1: (table i64 2 10 funcref)
        assertContainsRegex(text, """\(table(\s+\S+)?\s+i64\s+2\s+10\s+funcref\)""", "i64 table")
        // Imported memory 0: i64 1 2 shared, in the import descriptor.
        assertContainsRegex(text, """memory\s+i64\s+1\s+2\s+shared""", "shared i64 memory import")
        // Imported table 0: i64 1 funcref.
        assertContainsRegex(text, """table\s+i64\s+1\s+funcref""", "i64 table import")
    }

    @Test
    fun `imported memories show an unsigned i64 max and the page size`() {
        val text = allText(Memory64Fixtures.STUB_IMPORTS)
        // (import "env" "big" (memory i64 1 0x100000000)): max above the Int range, printed as an unsigned decimal.
        assertContainsRegex(text, """memory\s+i64\s+1\s+4294967296\b""", "i64 import max above 2^32")
        // (import "env" "small" (memory 1 (pagesize 1))): page size on an i32 import, wasm-tools spelling.
        assertContainsRegex(text, """memory\s+1\s+\(pagesize\s+0x1\)""", "i32 import page size")
        assertTrue("(pagesize 1)" !in text, "only the 0x1 spelling is used:\n$text")
    }

    @Test
    fun `i32 memory renders exactly as before`() {
        val text = allText(Memory64Fixtures.LIMITS)
        // Defined memory 2 is `(memory 1 2)`: no address-type keyword, no shared, no pagesize.
        assertContainsRegex(text, """\(memory(\s+\S+)?\s+1\s+2\)""", "i32 memory")
    }

    @Test
    fun `extended-const data offset renders the whole expression`() {
        val text = allText(Memory64Fixtures.MEMARG)
        assertContainsRegex(text, """@ i64\.const 4294967296\b""", "plain i64 data offset")
        assertContainsRegex(text, """@ i64\.const 16 i64\.const 32 i64\.add\b""", "extended-const data offset")
    }

    @Test
    fun `function rows of the memarg fixture start at real instruction offsets`() {
        val rows = memory64Rows(memory64Parsed(Memory64Fixtures.MEMARG), WasmSectionKinds.CODE)
        val body = Memory64Fixtures.MEMARG_INSTRUCTION_OFFSETS
        val rowOffsets = rows
            .mapNotNull { row -> row.tokens.firstOrNull { it.kind.name == "OFFSET_ANNOTATION" }?.sourceOffset }
            .filter { it in body.first()..body.last() }
            .distinct()
            .sorted()
        assertEquals(body, rowOffsets, "every instruction row must start at a real instruction offset:\n" +
            rows.joinToString("\n") { it.text() })
    }
}
