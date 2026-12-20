package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * The operand-stack analyzer on one function that mixes the u32-limits branch (bulk memory, trunc_sat as a
 * two-byte singleton, a table import with max 0xFFFFFFFF) with memory64 and wide arithmetic. `memory.size` on an
 * i64 memory and `table.size` on an i64 table both push i64.
 */
class WasmStackShapeAnalyzerComboTest {
    private fun hex(s: String): ByteArray =
        s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /**
     * import table 1 0xffffffff funcref; memory i64 1; table i64 1 funcref. Body from 0x31 (locals 00):
     * 32 f32.const 0 (5) | 37 i32.trunc_sat_f32_s | 39 drop | 3a i64.const 1 x4 (8) | 42 i64.add128 (3: fc 13)
     */
    private val bytes: ByteArray = run {
        val body = "00" + "4300000000" + "fc00" + "1a" + "4201420142014201" + "fc13" + "1a" + "1a" +
            "420042004200" + "fc0a0000" + "3f00" + "1a" + "fc1001" + "1a" + "0b"
        val n = body.length / 2
        hex(
            "0061736d01000000 0104 01600000 0210 01 03656e76 0174 01 70 01 01 ffffffff0f" +
                "0302 0100 0404 01 70 04 01 0503 01 04 01 0a" + (n + 2).toString(16).padStart(2, '0') + "01" +
                n.toString(16).padStart(2, '0') + body,
        )
    }

    @Test
    fun `bulk memory, wide arithmetic, trunc_sat, i64 memory size and i64 table size together`() {
        val analyzer = assertNotNull(WasmStackShapeAnalyzer.create(bytes.toCommonByteBuffer()))
        val start = bytes.size - 39
        fun at(rel: Int): List<String> {
            val r = analyzer.stackAt(start + rel)
            val reason = (r as? WasmStackShapeResult.Unavailable)?.reason
            return assertIs<WasmStackShapeResult.Ok>(r, "at $rel: $reason").slots.map { it.type }
        }
        assertEquals(0, bytes[start].toInt())
        assertEquals(listOf("f32"), at(6))
        assertEquals(listOf("i32"), at(8))
        assertEquals(listOf("i64", "i64", "i64", "i64"), at(17))
        assertEquals(listOf("i64", "i64"), at(19))
        assertEquals(listOf("i64", "i64", "i64"), at(27))
        assertEquals(emptyList(), at(31))
        assertEquals(listOf("i64"), at(33))
        // table.size 1 addresses the defined i64 table.
        assertEquals(listOf("i64"), at(37))
    }
}
