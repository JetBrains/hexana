package org.jetbrains.hexana.providers.svmheap

/** The `layoutEncoding` value of a hub: 0..3 special, positive for instances, negative for arrays and hybrids. */
internal class LayoutEncoding(val value: Int) {
    val isInstance: Boolean get() = value > LAST_SPECIAL_VALUE
    val isArrayLike: Boolean get() = value < 0

    /** Array tag, bits 29-31. */
    val tag: Int get() = value ushr 29

    /** Offset of the first element, bits 8-19. */
    val baseOffset: Int get() = (value ushr 8) and 0xFFF

    /** Log2 of the element size, bits 0-7. */
    val indexShift: Int get() = value and 0xFF

    companion object {
        const val TAG_PRIMITIVE_ARRAY = 0b111
        const val TAG_OBJECT_ARRAY = 0b101
        private const val LAST_SPECIAL_VALUE = 3
    }
}

/** Heap-base-relative hub offset stored in the low 4 bytes of an object header. */
internal fun decodeHubOffset(header: Int, reservedHeaderBits: Int): Long {
    val unsigned = header.toLong() and 0xFFFFFFFFL
    // With 5 reserved bits the 8-byte aligned offset is stored shifted left by 2, on top of its own 3 zero bits.
    return if (reservedHeaderBits == 5) (unsigned ushr 5) shl 3 else unsigned and 7L.inv()
}
