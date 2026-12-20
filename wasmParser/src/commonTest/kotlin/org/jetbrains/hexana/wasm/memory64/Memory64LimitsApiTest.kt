package org.jetbrains.hexana.wasm.memory64

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.wasm.sections.WasmMemType
import org.jetbrains.hexana.wasm.sections.WasmTableExternalType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `WasmLimits.is64` and `WasmLimits.isShared` on the sealed base type.
 */
class Memory64LimitsApiTest {

    @Test
    fun `is64 is true for i64 memories and tables and false for the i32 memory`() = runTest {
        val f = parseFixture(Memory64Fixtures.LIMITS)
        val imports = with(f.module.importSection!!) { f.buffer.getImportRecords() }
        assertTrue((imports[0].type as WasmMemType).limits.is64)
        assertTrue((imports[1].type as WasmTableExternalType).limits.is64)
        assertTrue(with(f.module.tableSection!!) { f.buffer.scanTable() }.single().tableType.limits.is64)
        assertEquals(listOf(true, false, true), f.definedMemoryLimits().map { it.is64 })
    }

    @Test
    fun `isShared reflects the shared flag for i64 and i32 limits`() = runTest {
        val f = parseFixture(Memory64Fixtures.LIMITS)
        val imports = with(f.module.importSection!!) { f.buffer.getImportRecords() }
        assertTrue((imports[0].type as WasmMemType).limits.isShared)
        assertFalse((imports[1].type as WasmTableExternalType).limits.isShared)
        assertEquals(listOf(false, false, false), f.definedMemoryLimits().map { it.isShared })
    }
}
