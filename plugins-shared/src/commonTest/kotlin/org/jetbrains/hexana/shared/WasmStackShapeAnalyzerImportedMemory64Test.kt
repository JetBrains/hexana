package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Address types across the memory index space (imports first), and their flow through a wide-arithmetic op.
 *
 * Uses [Memory64Fixtures.IMPORTED] (`memory64-imported.wat`): memory 0 is an imported i64 memory, 1 an imported i32,
 * 2 a defined i32, 3 a defined i64. Function instruction offsets (`wasm-tools dump`): 0x41 `memory.size 1`,
 * 0x43 `memory.size 2`, 0x45 `memory.size 0`, 0x47 `i64.const 0`, 0x49 `memory.size 3`, 0x4B `i64.const 0`,
 * 0x4D `i64.add128`, 0x4F `drop`.
 */
class WasmStackShapeAnalyzerImportedMemory64Test {

    private fun types(offset: Int): List<String> {
        val analyzer = assertNotNull(
            WasmStackShapeAnalyzer.create(Memory64Fixtures.IMPORTED.toCommonByteBuffer()),
            "fixture must index",
        )
        val result = analyzer.stackAt(offset)
        val ok = assertIs<WasmStackShapeResult.Ok>(
            result,
            "expected Ok at 0x${offset.toString(16)}, got ${(result as? WasmStackShapeResult.Unavailable)?.reason}",
        )
        return ok.slots.map { it.type }
    }

    @Test
    fun `memory size of imported memories follows their address type`() {
        assertEquals(listOf("i32"), types(0x43), "imported i32 memory 1")
        assertEquals(listOf("i32", "i32", "i64"), types(0x47), "imported i64 memory 0")
    }

    @Test
    fun `memory size of defined memories follows their address type`() {
        assertEquals(listOf("i32", "i32"), types(0x45), "defined i32 memory 2")
        assertEquals(listOf("i32", "i32", "i64", "i64", "i64"), types(0x4B), "defined i64 memory 3")
    }

    @Test
    fun `add128 over 64-bit memory sizes leaves two i64 above the 32-bit sizes`() {
        assertEquals(listOf("i32", "i32", "i64", "i64", "i64", "i64"), types(0x4D), "operands")
        assertEquals(listOf("i32", "i32", "i64", "i64"), types(0x4F), "results")
    }
}
