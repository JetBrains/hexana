package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.parsing.common.NativeBinaryEndian
import org.jetbrains.hexana.parsing.common.NativeBinaryFormat
import org.jetbrains.hexana.parsing.common.NativeBinaryFormatDetector
import org.jetbrains.hexana.parsing.common.NativeBinaryReader
import org.jetbrains.hexana.parsing.common.NativeBinaryWordSize
import org.jetbrains.hexana.parsing.common.NativeByteRange
import org.jetbrains.hexana.parsing.common.NativeParseFailure
import org.jetbrains.hexana.parsing.common.NativeParseResult
import org.jetbrains.hexana.parsing.common.nativeParseFailure
import org.jetbrains.hexana.parsing.common.nativeParseSuccess
import org.jetbrains.hexana.providers.elf.ElfParser
import org.jetbrains.hexana.providers.macho.MachOParser
import org.jetbrains.hexana.providers.pe.PeParser

/** Finds the image heap section of a linked native image by its name. Reads headers and section tables only. */
internal object SvmHeapSectionLocator {
    fun locate(bytes: CommonByteBuffer): NativeParseResult<NativeByteRange> {
        val format = NativeBinaryFormatDetector.detect(bytes)
        val range = when {
            format is NativeBinaryFormat.Elf && format.isElf64LittleEndian() && format.fileType != ELF_RELOCATABLE -> elfSection(bytes)
            format is NativeBinaryFormat.MachO && format.isMachO64LittleEndian() -> {
                val header = MachOParser.parseHeader(bytes)
                if (header?.fileType == MACH_O_OBJECT) return unsupportedContainer("Mach-O object file")
                machOSection(bytes)
            }
            format is NativeBinaryFormat.Pe && format.wordSize == NativeBinaryWordSize.Bits64 -> peSection(bytes)
            else -> return unsupportedContainer(format?.displayName ?: "unknown format")
        }
        return range?.let { nativeParseSuccess(it) }
            ?: nativeParseFailure("svmheap.section_not_found", "The binary has no SVM image heap section.")
    }

    private fun unsupportedContainer(what: String): NativeParseFailure = nativeParseFailure(
        code = "svmheap.unsupported_container",
        message = "Expected a linked 64-bit little-endian ELF, Mach-O or PE image, got: $what.",
    )

    private fun NativeBinaryFormat.Elf.isElf64LittleEndian(): Boolean =
        wordSize == NativeBinaryWordSize.Bits64 && endian == NativeBinaryEndian.Little

    private fun NativeBinaryFormat.MachO.isMachO64LittleEndian(): Boolean =
        wordSize == NativeBinaryWordSize.Bits64 && endian == NativeBinaryEndian.Little

    private fun elfSection(bytes: CommonByteBuffer): NativeByteRange? {
        val header = ElfParser.parseHeader(bytes) ?: return null
        return ElfParser.parseSectionHeaders(bytes, header)?.firstOrNull { it.name == ".svm_heap" }?.contentRange
    }

    private fun machOSection(bytes: CommonByteBuffer): NativeByteRange? {
        val header = MachOParser.parseHeader(bytes) ?: return null
        val loadCommands = MachOParser.parseLoadCommands(bytes, header) ?: return null
        return MachOParser.parseSegments(bytes, header, loadCommands)
            ?.flatMap { it.sections }
            ?.firstOrNull { it.segmentName == "__SVM_HEAP" && it.name == "__svm_heap" }
            ?.contentRange
    }

    private fun peSection(bytes: CommonByteBuffer): NativeByteRange? {
        val dosHeader = PeParser.parseDosHeader(bytes) ?: return null
        val coffHeader = PeParser.parseCoffHeader(bytes, dosHeader) ?: return null
        // A PE image has no string table for section names, so the linker cuts ".svm_heap" to the 8 bytes of the header field.
        val section = PeParser.parseSections(bytes, dosHeader, coffHeader)?.firstOrNull { it.name == ".svm_hea" } ?: return null
        // Raw data is padded to the file alignment.
        val size = minOf(section.virtualSize, section.rawDataSize)
        return NativeBinaryReader(bytes).rangeOrNull(section.rawDataPointer.toULong(), size.toULong())
    }

    private const val ELF_RELOCATABLE = 1
    private const val MACH_O_OBJECT = 1u
}

/** Bounds-checked little-endian access to the heap section. Positions are relative to the section start. */
internal class SvmHeapSection(private val bytes: CommonByteBuffer, val range: NativeByteRange) {
    val size: Long = range.length
    private val start: Int = range.offset

    /** The unsigned int at [position], or -1 if it is not inside the section. */
    fun unsignedInt(position: Long): Long {
        if (position < 0 || position > size - 4) return -1
        val at = start + position.toInt()
        val value = byteAt(at) or (byteAt(at + 1) shl 8) or (byteAt(at + 2) shl 16) or (byteAt(at + 3) shl 24)
        return value.toLong() and 0xFFFFFFFFL
    }

    /** [length] bytes at [position], or `null` if they are not all inside the section. */
    fun bytes(position: Long, length: Int): ByteArray? {
        if (position < 0 || position > size - length) return null
        val at = start + position.toInt()
        return ByteArray(length) { bytes[at + it] }
    }

    /**
     * Position of the hub that a header at [position] refers to. The result can be any number, also outside the section, when there
     * is no header at [position].
     */
    fun hubPosition(position: Long, reservedHeaderBits: Int, heapBaseGap: Long): Long {
        val header = unsignedInt(position)
        return if (header < 0) -1 else decodeHubOffset(header.toInt(), reservedHeaderBits) - heapBaseGap
    }

    private fun byteAt(index: Int): Int = bytes[index].toInt() and 0xFF
}
