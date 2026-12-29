package org.jetbrains.hexana.wasm

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.sections.codeEntryOpcodesStart
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `code ::= size:u32 vec(locals) expr`: [codeEntryOpcodesStart] is the offset of the first byte of `expr`.
 *
 * Every entry sits behind [PADDING], so a result relative to the entry instead of the buffer fails as well.
 */
class CodeEntryOpcodesStartTest {

    @Test
    fun entry_without_locals() {
        // size, 0 groups | nop end
        assertOpcodesStart(expectedInEntry = 2, bytes(0x03, 0x00, 0x01, 0x0B))
    }

    @Test
    fun entry_with_one_group_of_locals() {
        // size, 1 group, 2 x i32 | nop end
        assertOpcodesStart(expectedInEntry = 4, bytes(0x05, 0x01, 0x02, 0x7F, 0x01, 0x0B))
    }

    @Test
    fun entry_with_two_groups_of_locals() {
        // size, 2 groups, 1 x i32, 2 x i64 | nop end
        assertOpcodesStart(expectedInEntry = 6, bytes(0x07, 0x02, 0x01, 0x7F, 0x02, 0x7E, 0x01, 0x0B))
    }

    @Test
    fun entry_with_a_size_of_two_bytes() {
        // size 130 = 82 01, 0 groups | 128 x nop, end
        val entry = bytes(0x82, 0x01, 0x00) + ByteArray(128) { 0x01 } + bytes(0x0B)
        assertOpcodesStart(expectedInEntry = 3, entry)
    }

    @Test
    fun entry_with_a_local_count_of_two_bytes() {
        // size, 1 group, 200 x i32 with 200 = C8 01 | nop end
        assertOpcodesStart(expectedInEntry = 5, bytes(0x06, 0x01, 0xC8, 0x01, 0x7F, 0x01, 0x0B))
    }

    @Test
    fun entry_with_a_value_type_of_two_bytes() {
        // size, 1 group, 1 x (ref null 0) | nop end
        assertOpcodesStart(expectedInEntry = 5, bytes(0x06, 0x01, 0x01, 0x63, 0x00, 0x01, 0x0B))
        // size, 2 groups, 1 x (ref func), 1 x i32 | nop end
        assertOpcodesStart(expectedInEntry = 7, bytes(0x08, 0x02, 0x01, 0x64, 0x70, 0x01, 0x7F, 0x01, 0x0B))
    }

    private fun assertOpcodesStart(expectedInEntry: Int, entry: ByteArray) {
        val buffer = (ByteArray(PADDING) { 0x7F } + entry).toCommonByteBuffer()
        assertEquals(PADDING + expectedInEntry, buffer.codeEntryOpcodesStart(PADDING))
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        const val PADDING = 5
    }
}
