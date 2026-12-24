package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer

/** Value of a string attribute or line table entry; null when Hexana cannot read it. */
internal fun CommonByteBuffer.dwarfString(form: Form, value: Any, accessor: DwarfAccessor): String? {
    val section = when (form) {
        Form.DW_FORM_string -> return value as? String
        Form.DW_FORM_line_strp -> accessor.section(".debug_line_str") as? DwarfStringSection
        Form.DW_FORM_strp -> accessor.debugStrSection()
        // The strx forms need a base offset that the line table header does not carry, strp_sup points into another file.
        else -> null
    } ?: return null
    val offset = dwarfUnsignedValue(value) ?: return null
    return with(section) { stringAt(offset) }
}

/**
 * "directory/file" of entry [fileIndex] (0-based, as in DWARF 5); null when the file name cannot be read.
 *
 * The file name is returned alone when its directory cannot be read. A relative directory stays relative:
 * it is not joined with the compilation directory.
 */
fun CommonByteBuffer.dwarf5FilePath(header: DwarfLineUnitHeader.Dwarf32LineUnitHeader.V5, fileIndex: Int): String? {
    val file = header.fileNames.getOrNull(fileIndex) ?: return null
    val fileName = entryPath(file, header.accessor) ?: return null
    val directory = file.find { it.formatName == LineNumberHeaderEntryFormatName.DW_LNCT_directory_index }
        ?.let { dwarfUnsignedValue(it.value) }
        ?.takeIf { it < header.directories.size.toULong() }
        ?.let { entryPath(header.directories[it.toInt()], header.accessor) }
    return dwarfSourcePath(directory ?: "", fileName)
}

private fun CommonByteBuffer.entryPath(entry: List<DwarfLineSection.Entry>, accessor: DwarfAccessor): String? =
    entry.find { it.formatName == LineNumberHeaderEntryFormatName.DW_LNCT_path }
        ?.let { dwarfString(it.form, it.value, accessor) }

/** [value] as returned by [readForm] when it is a non-negative integer of any width, null otherwise. */
internal fun dwarfUnsignedValue(value: Any): ULong? = when (value) {
    is ULong -> value
    is UInt -> value.toULong()
    is UShort -> value.toULong()
    is UByte -> value.toULong()
    is Long -> value.takeIf { it >= 0 }?.toULong()
    is Int -> value.takeIf { it >= 0 }?.toULong()
    is Short -> value.takeIf { it >= 0 }?.toULong()
    is Byte -> value.takeIf { it >= 0 }?.toULong()
    else -> null
}
