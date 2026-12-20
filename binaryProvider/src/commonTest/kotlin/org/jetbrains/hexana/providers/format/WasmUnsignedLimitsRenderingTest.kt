package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.document.io.toCommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The WAT renderer prints 32-bit table and memory limits as unsigned values. Bounds of 2^31 and above used to
 * make the import section undecodable, so no import rows rendered at all.
 */
class WasmUnsignedLimitsRenderingTest {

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

        /** `(module (table 0x80000000 0xffffffff funcref))`, built with the embedded `wat2wasm`. */
        val definedTable: ByteArray = hex("0061736d01000000 040d01 70 01 8080808008 ffffffff0f")
    }

    private fun renderAll(bytes: ByteArray): String {
        val snapshot = binaryDocumentOf(bytes.toCommonByteBuffer()).snapshot()
        val parsed = WasmParsedBinary.fromProvider(WasmBinaryProvider(snapshot.toCommonByteBuffer()), snapshot)
        val renderer = WasmHexanaWatRenderer(parsed)
        val tree = buildWasmChunkTree(parsed)
        return (0 until tree.totalChunks).joinToString("\n") { index ->
            renderer.render(parsed.snapshot, tree.chunkAt(index)).tokens.joinToString("") { it.text }
        }
    }

    // T7
    @Test
    fun `imported table with u32 max renders unsigned`() {
        val text = renderAll(Fixtures.importedTable)
        assertTrue("4294967295" in text, "imported table max must render as 4294967295:\n$text")
        assertTrue("\"m\"" in text, "the memory import after the table must render:\n$text")
        assertFalse("-1" in text, "no signed rendering of a u32 bound:\n$text")
    }

    // T7
    @Test
    fun `defined table with u32 bounds renders unsigned`() {
        val text = renderAll(Fixtures.definedTable)
        assertTrue("2147483648" in text, "table min must render as 2147483648:\n$text")
        assertTrue("4294967295" in text, "table max must render as 4294967295:\n$text")
        assertFalse("-2147483648" in text, "no signed rendering of a u32 bound:\n$text")
        assertFalse(" -1" in text, "no signed rendering of a u32 bound:\n$text")
    }
}
