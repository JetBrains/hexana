package org.jetbrains.hexana.wasm

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Pins how an import section with an undecodable entry degrades: the records decoded before the bad entry
 * survive, the failure offset is that entry's first byte, and entries after it are dropped (an import entry
 * has no length prefix, so there is no safe point to resume from).
 */
class ImportSectionPartialTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * Hand-assembled:
         * ```
         * 0x00 00 61 73 6d 01 00 00 00     header
         * 0x08 01 04 01 60 00 00           type section: (func)
         * 0x0e 02 10 02                    import section, 16 bytes, 2 entries
         * 0x11 03 "env" 01 "f" 00 00       import "env" "f" (func (type 0))
         * 0x19 03 "env" 01 "g" 7f          import "env" "g" with unknown extern kind 0x7f
         * ```
         */
        val goodThenBadImport: ByteArray = hex("0061736d01000000 010401600000 021002 03656e7601660000 03656e7601677f")

        const val BAD_ENTRY_OFFSET = 0x19
    }

    // T6
    @Test
    fun `bad entry keeps the decoded prefix`() {
        val buffer = Fixtures.goodThenBadImport.toCommonByteBuffer()
        val module = assertIs<WasmModule>(assertIs<WasmParseSuccess>(WasmParser().parse(buffer.duplicate())).wasmModule)
        val section = module.importSection!!

        val records = with(section) { buffer.duplicate().getImportRecords() }
        assertEquals(listOf("f"), records.map { it.name })

        val (prefix, failure) = with(section) { buffer.duplicate().getImportRecordsPartial() }
        assertEquals(listOf("f"), prefix.map { it.name })
        assertEquals(Fixtures.BAD_ENTRY_OFFSET, failure)
    }
}
