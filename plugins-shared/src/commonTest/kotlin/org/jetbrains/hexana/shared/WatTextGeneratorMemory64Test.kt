package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.wasm.sections.WasmFixedI32Limits
import org.jetbrains.hexana.wasm.sections.WasmFixedI64Limits
import org.jetbrains.hexana.wasm.sections.WasmOpenI32Limits
import org.jetbrains.hexana.wasm.sections.WasmOpenI64Limits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `generateCoreWat` / `limitsStr` print the i64 address type and `shared`
 * for imported memories and tables. Plain i32 limits print as before.
 */
class WatTextGeneratorMemory64Test {

    @Test
    fun `imported i64 memory and table carry the address type and shared`() {
        val wat = generateCoreWat(WasmBinaryProvider(Memory64Fixtures.LIMITS.toCommonByteBuffer()))
        assertTrue("(import \"env\" \"mem64\" (memory i64 1 2 shared))" in wat, "memory import line:\n$wat")
        assertTrue("(import \"env\" \"tab64\" (table i64 1 funcref))" in wat, "table import line:\n$wat")
    }

    @Test
    fun `imported memories show an unsigned i64 max and the page size`() {
        val wat = generateCoreWat(WasmBinaryProvider(Memory64Fixtures.STUB_IMPORTS.toCommonByteBuffer()))
        assertTrue("(import \"env\" \"big\" (memory i64 1 4294967296))" in wat, "i64 import with max 2^32:\n$wat")
        // One page-size spelling for all three renderers, the `wasm-tools print` one.
        assertTrue("(import \"env\" \"small\" (memory 1 (pagesize 0x1)))" in wat, "i32 import with page size:\n$wat")
    }

    @Test
    fun `limitsStr prints address type, shared and page size in wasm-tools order`() {
        assertEquals("i64 1", limitsStr(WasmOpenI64Limits(1)))
        assertEquals("i64 1 2 shared", limitsStr(WasmFixedI64Limits(1, 2, shared = true)))
        assertEquals("i64 1 (pagesize 0x1)", limitsStr(WasmOpenI64Limits(1, pageSizeLog2 = 0)))
        assertEquals("1 2 shared", limitsStr(WasmFixedI32Limits(1, 2, shared = true)))
        assertEquals("i64 0 18446744073709551615", limitsStr(WasmFixedI64Limits(0, -1L)))
    }

    @Test
    fun `plain i32 limits text is unchanged`() {
        assertEquals("1 2", limitsStr(WasmFixedI32Limits(1, 2)))
        assertEquals("1", limitsStr(WasmOpenI32Limits(1)))
    }
}
