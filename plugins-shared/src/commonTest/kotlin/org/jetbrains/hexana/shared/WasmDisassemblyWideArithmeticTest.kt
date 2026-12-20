package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.shared.WideArithmeticFixture.ADD128_AT
import org.jetbrains.hexana.shared.WideArithmeticFixture.ADD_AFTER_ADD128_AT
import org.jetbrains.hexana.shared.WideArithmeticFixture.ADD_AFTER_CONST_AT
import org.jetbrains.hexana.shared.WideArithmeticFixture.ADD_BEFORE_SUB128_AT
import org.jetbrains.hexana.shared.WideArithmeticFixture.MUL_WIDE_S_AT
import org.jetbrains.hexana.shared.WideArithmeticFixture.MUL_WIDE_U_AT
import org.jetbrains.hexana.shared.WideArithmeticFixture.SUB128_AT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Debugger disassembly ([WasmDisassemblyIndex]) over a function with all four wide-arithmetic ops.
 *
 * A wide op is at least two bytes (`0xFC` + LEB sub-opcode). If it were treated as an offset-less
 * 1-byte singleton, the backward offset deduction would shift the rows of the singletons around it.
 */
class WasmDisassemblyWideArithmeticTest {

    private fun rows(): List<WasmDisasmRow> {
        val index = assertNotNull(WasmDisassemblyIndex.create(WideArithmeticFixture.BYTES.toCommonByteBuffer()))
        assertEquals(1, index.codeEntries.size)
        return index.disassembleFunction(0)
    }

    @Test
    fun `disassembly offsets across wide ops`() {
        val rows = rows()
        assertEquals(WideArithmeticFixture.INSTRUCTION_OFFSETS, rows.map { it.offset }, "rows: $rows")

        val byOffset = rows.associate { it.offset to it.instruction.trim() }
        assertEquals("i64.add128", byOffset[ADD128_AT])
        assertEquals("i64.sub128", byOffset[SUB128_AT])
        assertEquals("i64.mul_wide_s", byOffset[MUL_WIDE_S_AT])
        assertEquals("i64.mul_wide_u", byOffset[MUL_WIDE_U_AT])
        // 1-byte singletons directly after and before a wide op get their real byte positions.
        assertEquals("i64.add", byOffset[ADD_AFTER_ADD128_AT])
        assertEquals("i64.add", byOffset[ADD_BEFORE_SUB128_AT])
        assertEquals("i64.add", byOffset[ADD_AFTER_CONST_AT])
        assertEquals("i64.xor", byOffset[ADD_AFTER_CONST_AT + 1])
        assertEquals("end", byOffset[ADD_AFTER_CONST_AT + 2])
    }
}
