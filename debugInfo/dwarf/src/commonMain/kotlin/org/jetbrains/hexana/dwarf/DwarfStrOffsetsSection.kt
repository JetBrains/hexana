package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.crossSectionOperation

/** `.debug_str_offsets`: offsets into `.debug_str`, found by index. */
class DwarfStrOffsetsSection(contentOffset: Int, contentSize: Int, accessor: DwarfAccessor) :
    DwarfSection(contentOffset, contentSize, accessor) {

    /** Entry [index] after [base], or null if it is not inside the section. */
    fun CommonByteBuffer.offsetAt(base: ULong, index: ULong, offsetSize: Int): ULong? {
        val start = entryPosition(base, index, offsetSize) ?: return null
        return crossSectionOperation {
            position(start)
            if (offsetSize == 8) getLongLE().toULong() else getIntLE().toUInt().toULong()
        }
    }
}
