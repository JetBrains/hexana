package org.jetbrains.hexana.wasm.memory64

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.wasm.opcodes.OpCodes
import org.jetbrains.hexana.wasm.opcodes.atomic.Atomic
import org.jetbrains.hexana.wasm.opcodes.vector.V128
import org.jetbrains.hexana.wasm.sections.UnparsedOpCode
import org.jetbrains.hexana.wasm.sections.WasmOpenI32Limits
import org.jetbrains.hexana.wasm.sections.WasmOpenI64Limits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `MemArg` keeps the u64 offset and the multi-memory index.
 *
 * Fixture `memory64/memory64-memarg.wat`: memory 0 is `i64 1`, memory 1 is `1` (i32). Function 0:
 * `i32.load offset=0x100000005` (memory 0), `i64.store 1 offset=8`, `i32.atomic.load 1 offset=8`,
 * `v128.load 1 offset=16`.
 */
class Memory64MemArgTest {

    @Test
    fun `memarg offset above 2^32 is not truncated`() = runTest {
        val ops = parseFixture(Memory64Fixtures.MEMARG).functionOps(0)
        val load = ops.filterIsInstance<OpCodes.Memory.i32.Load>().single()
        assertEquals(0x1_0000_0005L, load.value.offset)
        assertEquals("4294967301", load.value.offsetText)
        assertEquals(0, load.value.memIdx)
        assertEquals(2, load.value.align)
    }

    @Test
    fun `memarg keeps the memory index in a mixed 32-64 module`() = runTest {
        val f = parseFixture(Memory64Fixtures.MEMARG)
        val memories = f.definedMemoryLimits()
        assertIs<WasmOpenI64Limits>(memories[0], "memory 0 is the 64-bit memory")
        assertIs<WasmOpenI32Limits>(memories[1], "memory 1 is the 32-bit memory")

        val ops = f.functionOps(0)
        assertTrue(ops.none { it is UnparsedOpCode }, "no stream drift expected: $ops")

        val load = ops.filterIsInstance<OpCodes.Memory.i32.Load>().single()
        assertEquals(0, load.value.memIdx, "memory-0 load has no explicit memidx")

        val store = ops.filterIsInstance<OpCodes.Memory.i64.Store>().single()
        assertEquals(1, store.value.memIdx)
        assertEquals(8L, store.value.offset)
        assertEquals(3, store.value.align, "align bit 6 (multi-memory flag) must be cleared")

        val atomic = ops.filterIsInstance<Atomic.I32Load>().single()
        assertEquals(1, atomic.mem.memIdx)
        assertEquals(8L, atomic.mem.offset)

        val simd = ops.filterIsInstance<V128.Load>().single()
        assertEquals(1, simd.mem.memIdx)
        assertEquals(16L, simd.mem.offset)
    }

    @Test
    fun `offset at 2^64-1 and 10-byte LEB`() {
        val ops = parseBytes(Memory64Fixtures.MAX_OFFSET_MODULE).functionOps(0)
        assertTrue(ops.none { it is UnparsedOpCode }, "no stream drift expected: $ops")
        val load = ops.filterIsInstance<OpCodes.Memory.i32.Load>().single()
        assertEquals(-1L, load.value.offset, "u64 2^64-1 is stored as its raw 64 bits")
        assertEquals("18446744073709551615", load.value.offsetText)
        // The next opcode after the 10-byte LEB is `drop`: the cursor did not drift.
        val afterLoad = ops[ops.indexOf(load) + 1]
        assertIs<OpCodes.ParametricInstructions.Drop>(afterLoad)
    }
}
