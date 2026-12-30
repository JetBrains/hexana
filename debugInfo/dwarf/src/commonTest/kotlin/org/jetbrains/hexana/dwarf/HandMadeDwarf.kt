package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer

/** Little-endian bytes of a hand-made DWARF section. */
internal class DwarfBytes {
    private val content = mutableListOf<Byte>()
    val size: Int get() = content.size

    /** The lowest [width] bytes of [value]. */
    fun fixed(value: Long, width: Int) = apply { repeat(width) { content.add((value shr (8 * it)).toByte()) } }

    fun u1(value: Int) = fixed(value.toLong(), 1)
    fun u2(value: Int) = fixed(value.toLong(), 2)
    fun u4(value: Long) = fixed(value, 4)

    fun uleb(value: Long) = apply {
        var rest = value
        do {
            val byte = (rest and 0x7f).toInt()
            rest = rest ushr 7
            u1(if (rest == 0L) byte else byte or 0x80)
        } while (rest != 0L)
    }

    fun string(value: String) = raw(value.encodeToByteArray()).u1(0)

    fun raw(bytes: ByteArray) = apply { bytes.forEach { content.add(it) } }

    fun toByteArray(): ByteArray = content.toByteArray()
}

internal fun dwarfBytes(write: DwarfBytes.() -> Unit): ByteArray = DwarfBytes().apply(write).toByteArray()

/** One entry of `.debug_abbrev`; [attributes] are pairs of attribute code and form code. */
internal fun DwarfBytes.abbreviation(code: Int, tag: Int, hasChildren: Boolean, vararg attributes: Pair<Int, Int>) {
    uleb(code.toLong())
    uleb(tag.toLong())
    u1(if (hasChildren) 1 else 0)
    for ((name, form) in attributes) {
        uleb(name.toLong())
        uleb(form.toLong())
    }
    u2(0)
}

/** Size of the header of a compile unit, so that a test can say where the first DIE stands. */
internal fun unitHeaderSize(version: Int, dwarf64: Boolean): Int =
    (if (dwarf64) 12 else 4) + 2 + (if (dwarf64) 8 else 4) + 1 + (if (version >= 5) 1 else 0)

/** A compile unit whose length is right. The abbreviations are those at offset 0. */
internal fun DwarfBytes.unit(version: Int, dwarf64: Boolean = false, addressSize: Int = 4, dies: DwarfBytes.() -> Unit) {
    val offsetSize = if (dwarf64) 8 else 4
    val body = dwarfBytes {
        u2(version)
        if (version >= 5) {
            u1(1) // DW_UT_compile
            u1(addressSize)
            fixed(0, offsetSize)
        } else {
            fixed(0, offsetSize)
            u1(addressSize)
        }
        dies()
    }
    if (dwarf64) u4(0xffffffffL)
    fixed(body.size.toLong(), offsetSize)
    raw(body)
}

/** DWARF 5 line table of the 32-bit format with [program]. [names]: directories and files with their formats, by default none. */
internal fun DwarfBytes.lineTable(
    version: Int = 5,
    program: ByteArray = byteArrayOf(),
    names: DwarfBytes.() -> Unit = { repeat(4) { u1(0) } },
) {
    val afterHeaderLength = dwarfBytes {
        u1(1) // minimum_instruction_length
        u1(1) // maximum_operations_per_instruction
        u1(1) // default_is_stmt
        u1(0xfb) // line_base = -5
        u1(14) // line_range
        u1(13) // opcode_base
        intArrayOf(0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1).forEach { u1(it) }
        names()
    }
    u4((2 + 1 + 1 + 4 + afterHeaderLength.size + program.size).toLong())
    u2(version)
    u1(4) // address_size
    u1(0) // segment_selector_size
    u4(afterHeaderLength.size.toLong())
    raw(afterHeaderLength)
    raw(program)
}

/**
 * The [sections] in one buffer, by name.
 *
 * Every section has other bytes before it, so an offset in a section is never a valid position in the buffer.
 */
internal class HandMadeDwarf(sections: Map<String, ByteArray>) : DwarfAccessor {
    private val ranges = mutableMapOf<String, IntRange>()
    val buffer: CommonByteBuffer = dwarfBytes {
        for ((name, bytes) in sections) {
            repeat(16) { u1(0xaa) }
            ranges[name] = size until size + bytes.size
            raw(bytes)
        }
        repeat(16) { u1(0xaa) }
    }.toCommonByteBuffer()

    fun offsetOf(name: String): Int = ranges.getValue(name).first

    fun units(): List<CompilationUnitHeader<*>> = with(debugInfoSection()!!) { buffer.scanDwarfInfo() }

    override fun section(name: String): DwarfSection? {
        val range = ranges[name] ?: return null
        val offset = range.first
        val size = range.last + 1 - offset
        return when (name) {
            ".debug_line" -> DwarfLineSection(offset, size, this)
            ".debug_info" -> DwarfInfoSection(offset, size, this)
            ".debug_abbrev" -> DwarfAbbrevSection(offset, size, this)
            ".debug_str" -> DwarfStrSection(offset, size, this)
            ".debug_line_str" -> DwarfLineStrSection(offset, size, this)
            ".debug_addr" -> DwarfAddressSection(offset, size, this)
            ".debug_str_offsets" -> DwarfStrOffsetsSection(offset, size, this)
            else -> DwarfSection(offset, size, this)
        }
    }

    override fun debugLineSection() = section(".debug_line") as? DwarfLineSection
    override fun debugInfoSection() = section(".debug_info") as? DwarfInfoSection
    override fun debugAbbrevSection() = section(".debug_abbrev") as? DwarfAbbrevSection
    override fun debugStrSection() = section(".debug_str") as? DwarfStringSection
    override fun debugAddrSection() = section(".debug_addr") as? DwarfAddressSection
    override fun debugLocSection(): DwarfLocSection? = null
}

internal fun handMadeDwarf(vararg sections: Pair<String, ByteArray>) = HandMadeDwarf(sections.toMap())

internal fun DebugInformationEntry.field(attribute: Attribute): DieField = attributes.single { it.attribute.name == attribute }
