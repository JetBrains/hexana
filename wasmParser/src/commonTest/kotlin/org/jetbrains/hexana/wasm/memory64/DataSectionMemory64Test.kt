package org.jetbrains.hexana.wasm.memory64

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.wasm.opcodes.OpCodes
import org.jetbrains.hexana.wasm.opcodes.numeric.I64
import org.jetbrains.hexana.wasm.sections.WasmDataRecordActive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Active data segments of a 64-bit memory keep their `i64.const` offset expression,
 * including the extended-const form, losslessly.
 *
 * Fixture `memory64/memory64-memarg.wat`:
 * `(data (memory 0) (i64.const 0x100000000) "hi")` and
 * `(data (memory 0) (offset (i64.add (i64.const 0x10) (i64.const 0x20))) "x")`.
 */
class DataSectionMemory64Test {

    @Test
    fun `i64 data segment offsets are kept`() = runTest {
        val f = parseFixture(Memory64Fixtures.MEMARG)
        val records = with(f.module.dataSection!!) { f.buffer.scan() }
        assertEquals(2, records.size)

        val plain = assertIs<WasmDataRecordActive>(records[0])
        val plainExpr = plain.expression.filterNot { it is OpCodes.Flow.Terminal }
        assertEquals(1, plainExpr.size, "expected a single i64.const, got $plainExpr")
        assertEquals(0x1_0000_0000L, assertIs<I64.Const>(plainExpr[0]).value)
        assertEquals(2, plain.data.size)

        val extended = assertIs<WasmDataRecordActive>(records[1])
        val extExpr = extended.expression.filterNot { it is OpCodes.Flow.Terminal }
        assertEquals(3, extExpr.size, "expected i64.const, i64.const, i64.add, got $extExpr")
        assertEquals(0x10L, assertIs<I64.Const>(extExpr[0]).value)
        assertEquals(0x20L, assertIs<I64.Const>(extExpr[1]).value)
        assertIs<I64.Add>(extExpr[2])
        assertEquals(1, extended.data.size)
    }
}
