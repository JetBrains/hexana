package org.jetbrains.hexana.mcp.query

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.mcp.encodeHexanaJson
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.junit.Test
import kotlin.test.assertEquals

/**
 * MCP memory listing for 32-bit memories with u32 bounds of 2^31 and above, and the i32/i64 address type,
 * which must follow the limits class and not the Kotlin type of the bound.
 */
class MemoryUnsignedLimitsQueryTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * `(module (import "env" "m" (memory 0 0xffffffff)))`, hand-assembled: a memory maximum above 65536 pages
         * fails validation, but it is decodable.
         * ```
         * 0x08 02 0f 01                          import section, 15 bytes, 1 entry
         * 0x0b 03 "env" 01 "m" 02 01 00 ff ff ff ff 0f
         * ```
         */
        val u32Memory: ByteArray = hex("0061736d01000000 020f01 03656e76016d02 01 00 ffffffff0f")

        /** `(module (import "env" "m" (memory i64 1 2)))`, built with the embedded `wat2wasm`. */
        val i64Memory: ByteArray = hex("0061736d01000000 020b01 03656e76016d02 05 01 02")

        /** `(module (import "env" "m" (memory 1 2)))`, built with the embedded `wat2wasm`. */
        val smallI32Memory: ByteArray = hex("0061736d01000000 020b01 03656e76016d02 01 01 02")
    }

    private fun limitJson(bytes: ByteArray): String {
        val memory = WasmBinaryProvider(bytes.toCommonByteBuffer()).readMemory().memories.single()
        return encodeHexanaJson(memory.limit)
    }

    // T10
    @Test
    fun `imported memory with u32 max lists unsigned bounds and i32 address type`() {
        assertEquals(
            """{"addressType":"i32","min":0,"max":4294967295,"hasMax":true,"range":"0..4294967295","flag":"0x01"}""",
            limitJson(Fixtures.u32Memory),
        )
    }

    // T10: pins the address type for both widths.
    @Test
    fun `i64 memory still reports i64`() {
        assertEquals(
            """{"addressType":"i64","min":1,"max":2,"hasMax":true,"range":"1..2","flag":"0x05"}""",
            limitJson(Fixtures.i64Memory),
        )
    }

    // T10: output for an ordinary i32 memory does not change.
    @Test
    fun `small i32 memory output is unchanged`() {
        assertEquals(
            """{"addressType":"i32","min":1,"max":2,"hasMax":true,"range":"1..2","flag":"0x01"}""",
            limitJson(Fixtures.smallI32Memory),
        )
    }
}
