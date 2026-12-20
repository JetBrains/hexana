package org.jetbrains.hexana.mcp

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.mcp.query.readDataSegments
import org.jetbrains.hexana.mcp.query.readFunctionCallGraph
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * MCP output for a module that mixes a 64-bit memory (0) and a 32-bit memory (1).
 * Reads the committed wasmParser fixture `memory64/memory64-memarg.wasm` (mcp/core is two levels below the root).
 *
 * (a) WAT text keeps the u64 offset and prints the memidx; (b) the memory-write result carries the offset as a Long;
 * (c) the data-segment query reports the i64 address type and the i64 offset expression.
 * The `memoryIndex` field of (b) is covered by [Memory64MemoryIndexTest].
 */
class Memory64QueriesTest {

    private fun provider(): WasmBinaryProvider {
        val file = File("../../wasmParser/src/commonTest/resources/memory64/memory64-memarg.wasm")
        assertTrue(file.exists(), "fixture must exist: ${file.absolutePath}")
        return WasmBinaryProvider(file.readBytes().toCommonByteBuffer())
    }

    @Test
    fun `function WAT keeps the u64 offset and the memidx`() {
        val wat = assertNotNull(provider().getCodeRecordByIndex(0)).opCodes.wat()
        assertTrue("i32.load offset=4294967301 align=2" in wat, "u64 offset in WAT:\n$wat")
        assertTrue("i64.store 1 offset=8 align=3" in wat, "memidx before offset in WAT:\n$wat")
        assertTrue("memory.size 1" in wat, "memory.size memidx in WAT:\n$wat")
    }

    @Test
    fun `memory write result carries the store offset`() {
        val result = provider().readFunctionCallGraph(listOf(0)).functions.single()
        val store = result.directMemoryWrites.single { it.op.startsWith("i64.store") }
        assertEquals(8L, store.memoryOffset?.toLong())
        assertEquals(3, store.alignment)
        assertTrue("i64.store 1 offset=8" in store.text, "store text: ${store.text}")
    }

    @Test
    fun `data segment query reports the i64 address type and offset expression`() {
        val result = provider().readDataSegments(
            segmentStartInclusive = 0,
            segmentEndExclusive = Int.MAX_VALUE,
            includeExports = false,
            includeGlobals = false,
            minByteLength = null,
        )
        val memory0 = result.memory.single { it.memidx == 0 }
        assertEquals("i64", memory0.limits.addressType)
        assertEquals("i32", result.memory.single { it.memidx == 1 }.limits.addressType)
        val segment0 = result.segments.single { it.dataidx == 0 }
        assertTrue(segment0.offsetExpr.orEmpty().contains("i64.const 4294967296"), "offsetExpr: ${segment0.offsetExpr}")
        val segment1 = result.segments.single { it.dataidx == 1 }
        val ext = segment1.offsetExpr.orEmpty()
        assertTrue("i64.const 16" in ext && "i64.const 32" in ext && "i64.add" in ext, "extended-const offsetExpr: $ext")
    }
}
