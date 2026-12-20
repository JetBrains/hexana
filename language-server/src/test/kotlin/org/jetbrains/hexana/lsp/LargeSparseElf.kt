package org.jetbrains.hexana.lsp

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path

/**
 * The 3 GiB sparse ELF64 used by the large-file tests, the TypeScript `noWholeFileInHost` proof and
 * the VS Code UI tests (same layout as `LargeElfTest` in plugins-shared).
 *
 * - `.text` sits at [TEXT_OFFSET] (2.5 GiB) and holds [MARKER], the bytes a hex search looks for.
 * - The section header table and the name table sit past 3 GiB.
 *
 * Sparse, so nothing big is written.
 */
object LargeSparseElf {
    const val SIZE: Long = 3L * 1024 * 1024 * 1024 + 0x1000
    const val TEXT_OFFSET: Long = 5L * 512 * 1024 * 1024
    const val SECTION_TABLE_OFFSET: Long = 3L * 1024 * 1024 * 1024
    const val NAMES_OFFSET: Long = SECTION_TABLE_OFFSET + 0x100

    /** The named marker at 2.5 GiB: ASCII `HEXANA-MARKER-2.5GiB`. */
    val MARKER: ByteArray = "HEXANA-MARKER-2.5GiB".encodeToByteArray()

    private val names = "\u0000.text\u0000.shstrtab\u0000".encodeToByteArray()

    fun write(file: Path): Path {
        RandomAccessFile(file.toFile(), "rw").use { raf ->
            raf.setLength(SIZE)
            raf.write(header())
            raf.seek(TEXT_OFFSET); raf.write(MARKER)
            raf.seek(SECTION_TABLE_OFFSET)
            raf.write(ByteArray(64))
            raf.write(section(name = 1, type = 1, flags = 6, address = 0x400000, offset = TEXT_OFFSET, length = MARKER.size.toLong()))
            raf.write(section(name = 7, type = 3, flags = 0, address = 0, offset = NAMES_OFFSET, length = names.size.toLong()))
            raf.seek(NAMES_OFFSET); raf.write(names)
        }
        return file
    }

    private fun le(capacity: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun header() = le(64) {
        put(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0))
        position(0x10); putShort(2); putShort(0x3E); putInt(1)
        putLong(0x400000) // entry
        putLong(0) // phoff
        putLong(SECTION_TABLE_OFFSET)
        putInt(0) // flags
        putShort(64); putShort(56); putShort(0) // ehsize, phentsize, phnum
        putShort(64); putShort(3); putShort(2) // shentsize, shnum, shstrndx
    }

    private fun section(name: Int, type: Int, flags: Long, address: Long, offset: Long, length: Long) = le(64) {
        putInt(name); putInt(type); putLong(flags); putLong(address); putLong(offset); putLong(length)
        putInt(0); putInt(0); putLong(1); putLong(0)
    }
}
