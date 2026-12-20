package org.jetbrains.hexana.mcp

import org.jetbrains.hexana.wasm.opcodes.numeric.I64
import org.junit.Test
import kotlin.test.assertEquals

/**
 * MCP WAT rendering of the wide-arithmetic proposal ops (`0xFC 19..22`).
 *
 * The ops must have explicit arms in `wat.kt`: the reflective `mnemonic()` fallback derives the text
 * from the class name, which R8 renames in the release MCP/CLI archives.
 */
class WatRenderingWideArithmeticTest {

    @Test
    fun `MCP wat renders wide arithmetic`() {
        val ops = listOf(I64.Add128(1), I64.Sub128(3), I64.MulWideS(5), I64.MulWideU(7))
        assertEquals("i64.add128\ni64.sub128\ni64.mul_wide_s\ni64.mul_wide_u", ops.wat())
    }
}
