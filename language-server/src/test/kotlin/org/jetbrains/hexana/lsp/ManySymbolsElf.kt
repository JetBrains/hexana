package org.jetbrains.hexana.lsp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/**
 * Generator of the fixture for the 50,000-row cap: a small ELF64 (x86-64, little endian) with [SYMBOL_COUNT]
 * global function symbols `f0` .. `f59999`, so its `Symbols` table has more rows than the webview loads
 * (`REMOTE_TABLE_ROW_CAP = 50_000`). The server tests and the UI test of the cap prologue use this generator.
 *
 * Layout: ELF header, `.text` at 0x1000 (4 bytes of `ret` per symbol), `.symtab`, `.strtab`, `.shstrtab`, and the
 * section header table last. About 2.2 MB.
 */
object ManySymbolsElf {
    const val SYMBOL_COUNT: Int = 60_000

    private const val TEXT_OFFSET = 0x1000L
    private const val TEXT_ADDRESS = 0x400000L
    private const val FUNCTION_SIZE = 4L
    private const val SYMBOL_ENTRY_SIZE = 24

    /** Section indexes in the header table. */
    private const val TEXT = 1
    private const val STRTAB = 3
    private const val SHSTRTAB = 4

    fun write(file: Path): Path {
        Files.write(file, bytes())
        return file
    }

    fun bytes(): ByteArray {
        val textSize = SYMBOL_COUNT * FUNCTION_SIZE
        val text = ByteArray(textSize.toInt()) { 0xC3.toByte() }

        val strtab = ByteArrayOutputStream().apply { write(0) }
        val symtab = ByteArrayOutputStream()
        symtab.write(ByteArray(SYMBOL_ENTRY_SIZE)) // the null symbol
        for (i in 0 until SYMBOL_COUNT) {
            val nameOffset = strtab.size()
            strtab.write("f$i".encodeToByteArray())
            strtab.write(0)
            symtab.write(
                le(SYMBOL_ENTRY_SIZE) {
                    putInt(nameOffset)
                    put(0x12.toByte()) // STB_GLOBAL << 4 | STT_FUNC
                    put(0.toByte()) // st_other
                    putShort(TEXT.toShort())
                    putLong(TEXT_ADDRESS + i * FUNCTION_SIZE)
                    putLong(FUNCTION_SIZE)
                },
            )
        }
        val shstrtab = "\u0000.text\u0000.symtab\u0000.strtab\u0000.shstrtab\u0000".encodeToByteArray()

        val symtabOffset = TEXT_OFFSET + textSize
        val strtabOffset = symtabOffset + symtab.size()
        val shstrtabOffset = strtabOffset + strtab.size()
        val sectionTableOffset = align8(shstrtabOffset + shstrtab.size)

        val out = ByteArrayOutputStream()
        out.write(header(sectionTableOffset))
        out.write(ByteArray((TEXT_OFFSET - 64).toInt()))
        out.write(text)
        out.write(symtab.toByteArray())
        out.write(strtab.toByteArray())
        out.write(shstrtab)
        out.write(ByteArray((sectionTableOffset - (shstrtabOffset + shstrtab.size)).toInt()))
        out.write(ByteArray(64)) // the null section
        out.write(section(name = 1, type = 1, flags = 6, address = TEXT_ADDRESS, offset = TEXT_OFFSET, size = textSize, align = 16))
        out.write(
            section(
                name = 7, type = 2, flags = 0, address = 0, offset = symtabOffset, size = symtab.size().toLong(),
                link = STRTAB, info = 1, align = 8, entrySize = SYMBOL_ENTRY_SIZE.toLong(),
            ),
        )
        out.write(section(name = 15, type = 3, flags = 0, address = 0, offset = strtabOffset, size = strtab.size().toLong()))
        out.write(section(name = 23, type = 3, flags = 0, address = 0, offset = shstrtabOffset, size = shstrtab.size.toLong()))
        return out.toByteArray()
    }

    private fun align8(value: Long): Long = (value + 7) and 7L.inv()

    private fun le(capacity: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun header(sectionTableOffset: Long) = le(64) {
        put(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0))
        position(0x10)
        putShort(2) // ET_EXEC
        putShort(0x3E) // EM_X86_64
        putInt(1)
        putLong(TEXT_ADDRESS) // entry
        putLong(0) // phoff
        putLong(sectionTableOffset)
        putInt(0) // flags
        putShort(64); putShort(56); putShort(0) // ehsize, phentsize, phnum
        putShort(64); putShort(5); putShort(SHSTRTAB.toShort()) // shentsize, shnum, shstrndx
    }

    private fun section(
        name: Int,
        type: Int,
        flags: Long,
        address: Long,
        offset: Long,
        size: Long,
        link: Int = 0,
        info: Int = 0,
        align: Long = 1,
        entrySize: Long = 0,
    ) = le(64) {
        putInt(name); putInt(type); putLong(flags); putLong(address); putLong(offset); putLong(size)
        putInt(link); putInt(info); putLong(align); putLong(entrySize)
    }
}
