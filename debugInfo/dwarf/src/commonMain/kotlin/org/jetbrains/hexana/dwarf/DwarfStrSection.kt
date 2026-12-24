package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.crossSectionOperation


open class DwarfStringSection(contentOffset: Int, contentSize: Int, accessor: DwarfAccessor) : DwarfSection(
    contentOffset,
    contentSize,
    accessor
) {
    fun CommonByteBuffer.scanDwarfStr():List<StringTableEntry> {
        position(contentOffset)
        val entries = mutableListOf<StringTableEntry>()
        var entryOffset = contentOffset
        while (position() < contentOffset + contentSize) {
           val v = get()
           if (v == 0.toByte()) {
               entries.add(StringTableEntry((entryOffset - contentOffset).toUInt(), entryOffset, position() - entryOffset - 1))
               entryOffset = position()
           }
        }
        return entries
    }

    /** The string at [offset] from the section start, or null when it does not start and end inside the section. */
    fun CommonByteBuffer.stringAt(offset: ULong): String? {
        if (offset >= contentSize.toULong()) return null
        val start = contentOffset + offset.toInt()
        val sectionEnd = minOf(contentOffset + contentSize, limit())
        val end = (start until sectionEnd).firstOrNull { get(it) == 0.toByte() } ?: return null
        return crossSectionOperation {
            position(start)
            val buf = ByteArray(end - start)
            get(buf, 0, buf.size)
            buf.decodeToString()
        }
    }
}

class DwarfStrSection(contentOffset: Int, contentSize: Int, accessor: DwarfAccessor):
    DwarfStringSection(contentOffset, contentSize, accessor)
class DwarfLineStrSection(contentOffset: Int, contentSize: Int, accessor: DwarfAccessor):
    DwarfStringSection(contentOffset, contentSize, accessor)

class StringTableEntry(val originalOffset: UInt, val offset: Int, val length: Int) {
    fun CommonByteBuffer.str(): String {
        return crossSectionOperation {
            position(offset)
            val buf = ByteArray(length)
            get(buf, 0, length)
            buf.decodeToString()
        }
    }
}

