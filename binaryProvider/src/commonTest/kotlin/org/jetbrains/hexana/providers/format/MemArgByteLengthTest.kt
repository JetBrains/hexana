package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The shared `memArgByteLength(source, at)` helper returns the encoded length of a memarg (align [+ memidx] + offset) starting at `at`.
 *
 * Offsets below are the memarg starts (one byte after the opcode, or after the prefix + sub-opcode) in
 * [Memory64Fixtures.MEMARG] and [Memory64Fixtures.MAX_OFFSET_MODULE].
 */
class MemArgByteLengthTest {

    private val memarg = binaryDocumentOf(Memory64Fixtures.MEMARG.toCommonByteBuffer()).byteSource()

    @Test
    fun `plain memarg with a 5-byte offset`() {
        // i32.load at 32: 28 | 02 85 80 80 80 10
        assertEquals(6, memArgByteLength(memarg, 33L))
    }

    @Test
    fun `memarg with memidx`() {
        // i64.store 1 offset=8 at 44: 37 | 43 01 08
        assertEquals(3, memArgByteLength(memarg, 45L))
        // i32.atomic.load 1 offset=8 at 50: fe 10 | 42 01 08
        assertEquals(3, memArgByteLength(memarg, 52L))
        // v128.load 1 offset=16 at 58: fd 00 | 44 01 10
        assertEquals(3, memArgByteLength(memarg, 60L))
    }

    @Test
    fun `memarg with a 10-byte offset`() {
        val source = binaryDocumentOf(Memory64Fixtures.MAX_OFFSET_MODULE.toCommonByteBuffer()).byteSource()
        // i32.load at 30: 28 | 02 ff ff ff ff ff ff ff ff ff 01
        assertEquals(11, memArgByteLength(source, 31L))
    }
}
