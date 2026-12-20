package org.jetbrains.hexana.mcp

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.mcp.query.readFunctionCallGraph
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `FunctionMemoryWriteResult.memoryOffset` is a `Long?` and
 * `memoryIndex: Int?` is set only for a non-zero memory index.
 *
 * The memory-0 store comes from a hand-written module (`memory64-memarg.wat` only stores to memory 1):
 * `(module (memory i64 1) (func i64.const 0 i64.const 7 i64.store offset=4294967301))`.
 */
class Memory64MemoryIndexTest {

    private fun memargFixture(): WasmBinaryProvider {
        val file = File("../../wasmParser/src/commonTest/resources/memory64/memory64-memarg.wasm")
        assertTrue(file.exists(), "fixture must exist: ${file.absolutePath}")
        return WasmBinaryProvider(file.readBytes().toCommonByteBuffer())
    }

    @Test
    fun `store to memory 1 reports memoryIndex 1`() {
        val result = memargFixture().readFunctionCallGraph(listOf(0)).functions.single()
        val store = result.directMemoryWrites.single { it.op.startsWith("i64.store") }
        val offset: Long? = store.memoryOffset
        assertEquals(8L, offset)
        assertEquals(1, store.memoryIndex)
    }

    /**
     * `memoryArgumentOrNull` must cover `Atomic.*Store*` and `V128.Store*`, so the
     * memory index of those stores reaches `memoryIndex` even though their WAT text has no memarg.
     * Hand-written module, two i32 memories:
     * `i32.const 0 i32.const 7 i32.atomic.store 1 offset=8` and `i32.const 0 i32.const 5 i32x4.splat v128.store 1 offset=16`.
     */
    @Test
    fun `atomic and simd stores to memory 1 report memoryIndex 1`() {
        val bytes = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x04, 0x01, 0x60, 0x00, 0x00, // type 0: () -> ()
            0x03, 0x02, 0x01, 0x00, // func 0: type 0
            0x05, 0x05, 0x02, 0x00, 0x01, 0x00, 0x01, // memories 0 and 1: i32, min 1
            0x0A, 0x18, 0x01, 0x16, 0x00, // code: 1 body, size 22, 0 locals
            0x41, 0x00, 0x41, 0x07, // i32.const 0, i32.const 7
            0xFE.toByte(), 0x17, 0x42, 0x01, 0x08, // i32.atomic.store 1 offset=8 (align 2 | 0x40, memidx 1)
            0x41, 0x00, 0x41, 0x05, // i32.const 0, i32.const 5
            0xFD.toByte(), 0x11, // i32x4.splat
            0xFD.toByte(), 0x0B, 0x44, 0x01, 0x10, // v128.store 1 offset=16 (align 4 | 0x40, memidx 1)
            0x0B, // end
        )
        val result = WasmBinaryProvider(bytes.toCommonByteBuffer()).readFunctionCallGraph(listOf(0)).functions.single()
        val writes = result.directMemoryWrites
        assertEquals(2, writes.size, "atomic store and v128 store must both be memory writes: $writes")
        assertEquals(listOf<Long?>(8L, 16L), writes.map { it.memoryOffset }.sortedBy { it }, "store offsets: $writes")
        assertEquals(listOf<Int?>(1, 1), writes.map { it.memoryIndex }, "store memory indices: $writes")
    }

    @Test
    fun `store to memory 0 has no memoryIndex and a u64 offset`() {
        val bytes = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x04, 0x01, 0x60, 0x00, 0x00, // type 0: () -> ()
            0x03, 0x02, 0x01, 0x00, // func 0: type 0
            0x05, 0x03, 0x01, 0x04, 0x01, // memory 0: i64, min 1
            0x0A, 0x0F, 0x01, 0x0D, 0x00, // code: 1 body, size 13, 0 locals
            0x42, 0x00, // i64.const 0
            0x42, 0x07, // i64.const 7
            0x37, 0x03, 0x85.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10, // i64.store offset=0x100000005
            0x0B, // end
        )
        val result = WasmBinaryProvider(bytes.toCommonByteBuffer()).readFunctionCallGraph(listOf(0)).functions.single()
        val store = result.directMemoryWrites.single()
        assertEquals(0x1_0000_0005L, store.memoryOffset)
        assertNull(store.memoryIndex)
    }
}
