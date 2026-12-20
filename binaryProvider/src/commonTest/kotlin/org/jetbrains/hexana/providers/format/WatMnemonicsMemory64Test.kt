package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.wasm.opcodes.MemArg
import org.jetbrains.hexana.wasm.opcodes.OpCodes
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The IDE WAT view's mnemonic text for memory64 / multi-memory memargs and for
 * `memory.size` / `memory.grow` on a non-zero memory. Output for memIdx 0 and small offsets stays as before.
 *
 * Uses [Memory64Fixtures.MEMARG] (`memory64-memarg.wat`), function 0.
 */
class WatMnemonicsMemory64Test {

    private val ops = memory64FunctionOps(Memory64Fixtures.MEMARG)

    @Test
    fun `offset above 2^32 renders as an unsigned decimal`() {
        val load = ops.filterIsInstance<OpCodes.Memory.i32.Load>().single()
        assertEquals("i32.load offset=4294967301", watFor(load))
    }

    @Test
    fun `memidx renders before the offset`() {
        val store = ops.filterIsInstance<OpCodes.Memory.i64.Store>().single()
        assertEquals("i64.store 1 offset=8", watFor(store))
    }

    @Test
    fun `memory size and grow show a non-zero memidx`() {
        val sizes = ops.filterIsInstance<OpCodes.Memory.Size>()
        assertEquals(listOf("memory.size", "memory.size 1"), sizes.map { watFor(it) })
        val grow = ops.filterIsInstance<OpCodes.Memory.Grow>().single()
        assertEquals("memory.grow", watFor(grow))
    }

    @Test
    fun `memidx 0 output is unchanged`() {
        assertEquals("i32.load offset=4", watFor(OpCodes.Memory.i32.Load(MemArg(2, 4))))
        assertEquals("i64.store offset=8 align=4", watFor(OpCodes.Memory.i64.Store(MemArg(2, 8))))
        assertEquals("memory.size", watFor(OpCodes.Memory.Size(0u)))
        assertEquals("memory.grow", watFor(OpCodes.Memory.Grow(0u)))
    }
}
