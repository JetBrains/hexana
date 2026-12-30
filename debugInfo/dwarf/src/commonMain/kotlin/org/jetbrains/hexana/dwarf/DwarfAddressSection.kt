package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.crossSectionOperation

class DwarfAddressSection(contentOffset: Int, contentSize: Int, accessor: DwarfAccessor) :
    DwarfSection(
        contentOffset,
        contentSize,
        accessor
    ) {

    fun CommonByteBuffer.addr1(off: Int): UByte = crossSectionOperation {
        position(contentOffset + off)
        get().toUByte()
    }

    fun CommonByteBuffer.addr2(off: Int): UShort = crossSectionOperation {
        position(contentOffset + off)
        getShortLE().toUShort()
    }

    fun CommonByteBuffer.addr4(off: Int): UInt = crossSectionOperation {
        position(contentOffset + off)
        getIntLE().toUInt()
    }

    /** Address [index] after [base], or null if it is not inside the section or [addressSize] is not 4 or 8. */
    fun CommonByteBuffer.addrx(base: ULong, index: ULong, addressSize: Int): ULong? {
        if (addressSize != 4 && addressSize != 8) return null
        val start = entryPosition(base, index, addressSize) ?: return null
        return crossSectionOperation {
            position(start)
            if (addressSize == 8) getLongLE().toULong() else getIntLE().toUInt().toULong()
        }
    }

}