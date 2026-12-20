package org.jetbrains.hexana.wasm.memory64

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.wasm.sections.WasmFixedI32Limits
import org.jetbrains.hexana.wasm.sections.WasmFixedI64Limits
import org.jetbrains.hexana.wasm.sections.WasmMemType
import org.jetbrains.hexana.wasm.sections.WasmOpenI64Limits
import org.jetbrains.hexana.wasm.sections.WasmTableExternalType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Limits of 64-bit memories and tables decode losslessly for definitions and
 * imports, alone and combined with the `shared` and custom-page-size flags.
 * `WasmLimits.is64` / `isShared` are covered by [Memory64LimitsApiTest].
 *
 * Fixture `memory64/memory64-limits.wat`:
 * imports: memory 0 `i64 1 2 shared` (flags 0x07), table 0 `i64 1 funcref` (flags 0x04);
 * defined: memory 1 `i64 1`, memory 2 `1 2` (i32), memory 3 `i64 1 (pagesize 1)` (flags 0x0C), table 1 `i64 2 10`.
 */
class Memory64LimitsTest {

    @Test
    fun `defined and imported i64 memories and tables decode u64 limits`() = runTest {
        val f = parseFixture(Memory64Fixtures.LIMITS)

        val imports = with(f.module.importSection!!) { f.buffer.getImportRecords() }
        assertEquals(2, imports.size)
        val importedMem = assertIs<WasmMemType>(imports[0].type).limits
        val importedMemLimits = assertIs<WasmFixedI64Limits>(importedMem)
        assertEquals(1L, importedMemLimits.min)
        assertEquals(2L, importedMemLimits.max)
        val importedTable = assertIs<WasmTableExternalType>(imports[1].type).limits
        val importedTableLimits = assertIs<WasmOpenI64Limits>(importedTable)
        assertEquals(1L, importedTableLimits.min)
        assertNull(importedTableLimits.max)

        val tables = with(f.module.tableSection!!) { f.buffer.scanTable() }
        assertEquals(1, tables.size)
        val tableLimits = assertIs<WasmFixedI64Limits>(tables[0].tableType.limits)
        assertEquals(2L, tableLimits.min)
        assertEquals(10L, tableLimits.max)

        val memories = f.definedMemoryLimits()
        assertEquals(3, memories.size)
        val mem1 = assertIs<WasmOpenI64Limits>(memories[0])
        assertEquals(1L, mem1.min)
        val mem2 = assertIs<WasmFixedI32Limits>(memories[1])
        assertEquals(1, mem2.min)
        assertEquals(2, mem2.max)
        assertIs<WasmOpenI64Limits>(memories[2])
    }

    @Test
    fun `u64 limit above 2^32 decodes losslessly`() {
        // (memory i64 1 0x100000001): flags 0x05, min 1, max ULEB128 81 80 80 80 10.
        val bytes = Memory64Fixtures.bytes(
            0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
            0x05, 0x08, 0x01, 0x05, 0x01, 0x81, 0x80, 0x80, 0x80, 0x10,
        )
        val f = parseBytes(bytes)
        val limits = assertIs<WasmFixedI64Limits>(f.definedMemoryLimits().single())
        assertEquals(1L, limits.min)
        assertEquals(0x1_0000_0001L, limits.max)
    }

    @Test
    fun `shared and pagesize combine with i64`() = runTest {
        val f = parseFixture(Memory64Fixtures.LIMITS)

        val imports = with(f.module.importSection!!) { f.buffer.getImportRecords() }
        val shared = assertIs<WasmFixedI64Limits>(assertIs<WasmMemType>(imports[0].type).limits)
        assertTrue(shared.shared, "flags 0x07 must decode shared = true")
        assertNull(shared.pageSizeLog2)

        val pageSized = assertIs<WasmOpenI64Limits>(f.definedMemoryLimits()[2])
        assertEquals(0, pageSized.pageSizeLog2, "flags 0x0C must decode pageSizeLog2 = 0 ((pagesize 1))")
        assertEquals(false, pageSized.shared)
    }
}
