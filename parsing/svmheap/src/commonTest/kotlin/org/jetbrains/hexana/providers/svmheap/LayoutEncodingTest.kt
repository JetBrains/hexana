package org.jetbrains.hexana.providers.svmheap

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LayoutEncodingTest {
    @Test
    fun `decodes layout encoding of instances arrays and hybrids`() {
        for (special in 0..3) {
            assertFalse(LayoutEncoding(special).isInstance, "special value $special")
            assertFalse(LayoutEncoding(special).isArrayLike, "special value $special")
        }

        val instance = LayoutEncoding(24)
        assertTrue(instance.isInstance)
        assertFalse(instance.isArrayLike)
        assertEquals(24, instance.value)

        // byte[] with base 16, Object[] with base 16 and 8-byte references, a hybrid with base 0xABC and 8-byte slots.
        assertArrayLike(0xE0001000.toInt(), tag = 0b111, baseOffset = 16, indexShift = 0)
        assertArrayLike(0xA0001003.toInt(), tag = 0b101, baseOffset = 16, indexShift = 3)
        assertArrayLike(0xC00ABC03.toInt(), tag = 0b110, baseOffset = 0xABC, indexShift = 3)
    }

    @Test
    fun `decodes hub offset with three and five reserved bits`() {
        for (gcBits in 0..7) {
            assertEquals(0x123458L, decodeHubOffset(0x123458 or gcBits, reservedHeaderBits = 3))
            // 0x123458 shl 2, plus identity hash state 0b10 in bits 3-4.
            assertEquals(0x123458L, decodeHubOffset(0x48D160 or 0b10000 or gcBits, reservedHeaderBits = 5))
        }
        assertEquals(0xFFFFFFF8L, decodeHubOffset(-1, reservedHeaderBits = 3), "the header is unsigned")
        assertEquals(0x3FFFFFF8L, decodeHubOffset(-1, reservedHeaderBits = 5), "the header is unsigned")
    }

    private fun assertArrayLike(value: Int, tag: Int, baseOffset: Int, indexShift: Int) {
        val encoding = LayoutEncoding(value)
        assertTrue(encoding.isArrayLike)
        assertFalse(encoding.isInstance)
        assertEquals(tag, encoding.tag)
        assertEquals(baseOffset, encoding.baseOffset)
        assertEquals(indexShift, encoding.indexShift)
    }
}
