package org.jetbrains.hexana.wasm.memory64

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.wasm.analysis.dispatch.DispatchCandidatesBuilder
import org.jetbrains.hexana.wasm.analysis.dispatch.IndirectIndexProvenance
import org.jetbrains.hexana.wasm.analysis.dispatch.resolveConstantIndirectIndex
import org.jetbrains.hexana.wasm.analysis.dispatch.resolveIndirectIndexProvenance
import org.jetbrains.hexana.wasm.opcodes.OpCodeWithOffset
import org.jetbrains.hexana.wasm.opcodes.OpCodes
import org.jetbrains.hexana.wasm.opcodes.numeric.I64
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Dispatch analysis over a 64-bit table.
 *
 * Fixture `memory64/table64-dispatch.wat`: `(table i64 4 funcref)`, funcidx 0 = `$a`, 1 = `$b`, 2 = `$caller`;
 * `(elem (table 0) (i64.const 1) func $a $b)`; `$caller` is `i64.const 2; call_indirect (type $t)`.
 * The i64 element offset must fill the slot image, and the constant i64 index must resolve to its slot.
 */
class DispatchCandidatesTable64Test {

    @Test
    fun `i64 element segment offset fills the slot image`() = runTest {
        val f = parseFixture(Memory64Fixtures.TABLE64_DISPATCH)
        val candidates = DispatchCandidatesBuilder(f.buffer, f.module).build()
        assertEquals(null, candidates.functionAtSlot(0))
        assertEquals(0, candidates.functionAtSlot(1), "slot 1 -> \$a")
        assertEquals(1, candidates.functionAtSlot(2), "slot 2 -> \$b")
        assertEquals(null, candidates.functionAtSlot(3))
    }

    @Test
    fun `i64 const call_indirect index resolves to its constant slot`() = runTest {
        val f = parseFixture(Memory64Fixtures.TABLE64_DISPATCH)
        val caller = f.functionOps(2)
        val site = caller.first { it is OpCodes.Flow.CallIndirect } as OpCodeWithOffset
        assertEquals(IndirectIndexProvenance.Const(2), resolveIndirectIndexProvenance(caller, site.offset))
        val slot = resolveConstantIndirectIndex(caller, site.offset)
        assertEquals(2, slot)

        val candidates = DispatchCandidatesBuilder(f.buffer, f.module).build()
        assertEquals(1, candidates.functionAtSlot(slot!!), "the constant slot 2 dispatches to \$b")
    }

    @Test
    fun `i64 const outside the Int range stays unknown`() {
        val site = OpCodes.Flow.CallIndirect(0, 0, offset = 20)
        val ops = listOf(I64.Const(0x1_0000_0000L, 10), site)
        assertEquals(IndirectIndexProvenance.Unknown, resolveIndirectIndexProvenance(ops, 20))
        val negative = listOf(I64.Const(-1L, 10), site)
        assertEquals(IndirectIndexProvenance.Unknown, resolveIndirectIndexProvenance(negative, 20))
    }
}
