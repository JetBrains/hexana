package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Operand-stack types of `memory.size` / `memory.grow` follow the address type of the
 * memory they name, in a module that mixes a 64-bit memory (0) and a 32-bit memory (1).
 *
 * Uses [Memory64Fixtures.STACK] (`memory64-stack.wat`), not `memory64-memarg.wat`: the analyzer reports
 * `Unavailable` for every offset after the first atomic/SIMD instruction (they render as WatMnemonics placeholders),
 * and that fixture has those before its `memory.size` ops.
 *
 * Function 0 instruction offsets (from the bytes): 0x1E `i64.const 0`, 0x20 `i32.load offset=4` (memory 0),
 * 0x23 `drop`, 0x24 `memory.size 0`, 0x26 `drop`, 0x27 `memory.size 1`, 0x29 `drop`, 0x2A `i64.const 1`,
 * 0x2C `memory.grow 0`, 0x2E `drop`, 0x2F `i32.const 1`, 0x31 `memory.grow 1`, 0x33 `drop`.
 * The stack at a `drop` is the stack right after the instruction before it.
 */
class WasmStackShapeAnalyzerMemory64Test {

    private fun analyzer(): WasmStackShapeAnalyzer =
        assertNotNull(WasmStackShapeAnalyzer.create(Memory64Fixtures.STACK.toCommonByteBuffer()), "fixture must index")

    private fun types(offset: Int): List<String> {
        val result = analyzer().stackAt(offset)
        val ok = assertIs<WasmStackShapeResult.Ok>(
            result,
            "expected Ok at 0x${offset.toString(16)}, got ${(result as? WasmStackShapeResult.Unavailable)?.reason}",
        )
        return ok.slots.map { it.type }
    }

    @Test
    fun `memory size of the 64-bit memory is i64`() = assertEquals(listOf("i64"), types(0x26))

    @Test
    fun `memory size of the 32-bit memory is i32`() = assertEquals(listOf("i32"), types(0x29))

    @Test
    fun `memory grow of the 64-bit memory is i64`() = assertEquals(listOf("i64"), types(0x2E))

    @Test
    fun `memory grow of the 32-bit memory is i32`() = assertEquals(listOf("i32"), types(0x33))

    @Test
    fun `load through an i64 address yields the load's own type`() = assertEquals(listOf("i32"), types(0x23))
}
