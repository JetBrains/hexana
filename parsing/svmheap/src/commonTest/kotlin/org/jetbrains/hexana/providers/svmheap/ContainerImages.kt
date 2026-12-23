package org.jetbrains.hexana.providers.svmheap

/** A minimal binary around [heap] bytes that start at [heapStart]. */
internal class ContainerImage(val bytes: ByteArray, val heapStart: Int)

private const val ELF_HEAP_START = 0x100

internal fun elfImage(heap: ByteArray, sectionName: String = ".svm_heap", fileType: Int = 3): ContainerImage {
    val names = "\u0000$sectionName\u0000.shstrtab\u0000".encodeToByteArray()
    val namesStart = align(ELF_HEAP_START + heap.size, 8)
    val sectionTable = align(namesStart + names.size, 8)
    val bytes = ByteArray(sectionTable + 3 * 64)
    byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1).copyInto(bytes)
    bytes.putUnsigned(0x10, fileType.toLong(), 2)
    bytes.putUnsigned(0x12, 0x3E, 2)
    bytes.putInt(0x14, 1)
    bytes.putUnsigned(0x28, sectionTable.toLong(), 8)
    bytes.putUnsigned(0x34, 64, 2)
    bytes.putUnsigned(0x3A, 64, 2)
    bytes.putUnsigned(0x3C, 3, 2)
    bytes.putUnsigned(0x3E, 2, 2)
    heap.copyInto(bytes, ELF_HEAP_START)
    names.copyInto(bytes, namesStart)

    fun section(index: Int, nameOffset: Int, type: Int, flags: Long, start: Int, size: Int) {
        val at = sectionTable + index * 64
        bytes.putInt(at, nameOffset)
        bytes.putInt(at + 0x04, type)
        bytes.putUnsigned(at + 0x08, flags, 8)
        bytes.putUnsigned(at + 0x18, start.toLong(), 8)
        bytes.putUnsigned(at + 0x20, size.toLong(), 8)
        bytes.putUnsigned(at + 0x30, 8, 8)
    }
    section(1, nameOffset = 1, type = 1, flags = 3, start = ELF_HEAP_START, size = heap.size)
    section(2, nameOffset = sectionName.length + 2, type = 3, flags = 0, start = namesStart, size = names.size)
    return ContainerImage(bytes, ELF_HEAP_START)
}

/** An arm64 Mach-O file whose heap section is not the first one in `__DATA`, as in images that GraalVM links. */
internal fun machOImage(heap: ByteArray, fileType: Int = 2, sectionName: String = "__svm_heap"): ContainerImage {
    val dataStart = 0x200
    val heapStart = 0x280
    val dataAddress = 0x100004000
    val bytes = ByteArray(heapStart + heap.size)
    val commandSize = 72 + 2 * 80
    bytes.putInt(0, 0xFEEDFACF.toInt())
    bytes.putInt(4, 0x0100000C)
    bytes.putInt(12, fileType)
    bytes.putInt(16, 1)
    bytes.putInt(20, commandSize)
    val segment = 32
    bytes.putInt(segment, 0x19)
    bytes.putInt(segment + 4, commandSize)
    "__DATA".encodeToByteArray().copyInto(bytes, segment + 8)
    bytes.putUnsigned(segment + 24, dataAddress, 8)
    bytes.putUnsigned(segment + 32, (bytes.size - dataStart).toLong(), 8)
    bytes.putUnsigned(segment + 40, dataStart.toLong(), 8)
    bytes.putUnsigned(segment + 48, (bytes.size - dataStart).toLong(), 8)
    bytes.putInt(segment + 64, 2)

    fun section(index: Int, name: String, start: Int, size: Int) {
        val at = segment + 72 + index * 80
        name.encodeToByteArray().copyInto(bytes, at)
        "__DATA".encodeToByteArray().copyInto(bytes, at + 16)
        bytes.putUnsigned(at + 32, dataAddress + start - dataStart, 8)
        bytes.putUnsigned(at + 40, size.toLong(), 8)
        bytes.putInt(at + 48, start)
    }
    section(0, "__data", start = dataStart, size = heapStart - dataStart)
    section(1, sectionName, start = heapStart, size = heap.size)
    heap.copyInto(bytes, heapStart)
    return ContainerImage(bytes, heapStart)
}

/** A universal binary with [slice] as its only architecture. */
internal fun fatMachOImage(slice: ByteArray): ByteArray {
    val sliceStart = 0x100
    val bytes = ByteArray(sliceStart + slice.size)
    listOf(0xCAFEBABE.toInt(), 1, 0x0100000C, 0, sliceStart, slice.size, 3).forEachIndexed { index, value ->
        for (i in 0 until 4) bytes[index * 4 + i] = (value ushr (24 - 8 * i)).toByte()
    }
    slice.copyInto(bytes, sliceStart)
    return bytes
}

/**
 * A PE32+ image. The section name goes into the raw 8-byte field of the section header, and raw data is padded to the 512-byte file
 * alignment, so it is longer than the virtual size.
 */
internal fun peImage(heap: ByteArray, sectionName: String = ".svm_hea"): ContainerImage {
    val heapStart = 0x200
    val rawSize = align(heap.size, 0x200)
    val bytes = ByteArray(heapStart + rawSize)
    val peHeader = 0x40
    val optionalHeaderSize = 112
    "MZ".encodeToByteArray().copyInto(bytes)
    bytes.putInt(0x3C, peHeader)
    "PE".encodeToByteArray().copyInto(bytes, peHeader)
    val coff = peHeader + 4
    bytes.putUnsigned(coff, 0x8664, 2)
    bytes.putUnsigned(coff + 2, 1, 2)
    bytes.putUnsigned(coff + 16, optionalHeaderSize.toLong(), 2)
    bytes.putUnsigned(coff + 18, 0x22, 2)
    val optional = coff + 20
    bytes.putUnsigned(optional, 0x20B, 2)
    bytes.putUnsigned(optional + 24, 0x140000000, 8)
    bytes.putInt(optional + 32, 0x1000)
    bytes.putInt(optional + 36, 0x200)
    bytes.putInt(optional + 56, 0x1000 + align(rawSize, 0x1000))
    bytes.putInt(optional + 60, heapStart)
    bytes.putCoffSection(optional + optionalHeaderSize, sectionName, virtualSize = heap.size, rawSize = rawSize, rawStart = heapStart)
    heap.copyInto(bytes, heapStart)
    return ContainerImage(bytes, heapStart)
}

/** An AMD64 COFF object file with one section. */
internal fun coffObject(heap: ByteArray): ByteArray {
    val heapStart = 20 + 40
    val bytes = ByteArray(heapStart + heap.size)
    bytes.putUnsigned(0, 0x8664, 2)
    bytes.putUnsigned(2, 1, 2)
    bytes.putCoffSection(20, ".svm_hea", virtualSize = 0, rawSize = heap.size, rawStart = heapStart)
    heap.copyInto(bytes, heapStart)
    return bytes
}

private fun ByteArray.putCoffSection(at: Int, name: String, virtualSize: Int, rawSize: Int, rawStart: Int) {
    val nameBytes = name.encodeToByteArray()
    require(nameBytes.size <= 8) { "A PE section header holds 8 name bytes, got '$name'" }
    nameBytes.copyInto(this, at)
    putInt(at + 8, virtualSize)
    putInt(at + 12, 0x1000)
    putInt(at + 16, rawSize)
    putInt(at + 20, rawStart)
    putInt(at + 36, 0xC0000040.toInt())
}
