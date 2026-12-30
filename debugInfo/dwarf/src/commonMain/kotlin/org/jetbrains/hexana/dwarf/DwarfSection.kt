package org.jetbrains.hexana.dwarf

open class DwarfEntry(val offset: Int, val size: Int)
open class DwarfSection(val contentOffset: Int, val contentSize: Int, val accessor: DwarfAccessor): DwarfEntry(contentOffset, contentSize)

interface DwarfAccessor {
    fun section(name: String): DwarfSection?

    fun debugLineSection(): DwarfLineSection?

    fun debugInfoSection(): DwarfInfoSection?

    fun debugAbbrevSection(): DwarfAbbrevSection?

    fun debugStrSection(): DwarfStringSection?

    fun debugAddrSection(): DwarfAddressSection?

    fun debugLocSection(): DwarfLocSection?

    fun debugStrOffsetsSection(): DwarfStrOffsetsSection? = section(".debug_str_offsets") as? DwarfStrOffsetsSection
}

/** Position in the buffer of entry [index] after [base], or null when the entry does not lie inside the section. */
internal fun DwarfSection.entryPosition(base: ULong, index: ULong, entrySize: Int): Int? {
    val size = contentSize.toULong()
    if (base > size || index >= (size - base) / entrySize.toULong()) return null
    return contentOffset + (base + index * entrySize.toULong()).toInt()
}
