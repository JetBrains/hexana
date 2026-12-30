package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.shared.HandMadeWasm.Bytes
import org.jetbrains.hexana.wasm.BaseModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The exact text of `.debug_info` rows whose attribute is an offset in `.debug_str`. */
class DwarfOutlineStringLabelTest {
    // Offsets: 0, 4, 9 (empty), 10 (no end mark).
    private val strings = Bytes().string("one").string("zwö").string("").raw("open".encodeToByteArray())

    @Test
    fun `strp in a 32-bit unit`() = assertLabels(dwarf64 = false)

    @Test
    fun `strp in a 64-bit unit`() = assertLabels(dwarf64 = true)

    @Test
    fun `strp without a string section`() {
        for (dwarf64 in listOf(false, true)) {
            assertEquals("DW_AT_name DW_FORM_strp 0: 'Unknown string'", label(0, dwarf64, strings = null))
        }
    }

    private fun assertLabels(dwarf64: Boolean) {
        for ((offset, text) in mapOf(0L to "one", 4L to "zwö", 9L to "")) {
            assertEquals("DW_AT_name DW_FORM_strp $offset: '$text'", label(offset, dwarf64, strings))
        }
        // Inside of a string, without an end mark, at the end of the section, behind it.
        for (offset in listOf(1L, 10L, 14L, 100L)) {
            assertEquals("DW_AT_name DW_FORM_strp $offset: 'Unknown string'", label(offset, dwarf64, strings))
        }
    }

    /** The row of the only attribute in a module with one unit. */
    private fun label(offset: Long, dwarf64: Boolean, strings: Bytes?): String {
        val module = Bytes().raw(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
        // Entry 1: compile unit without children, name as strp.
        module.customSection(".debug_abbrev", Bytes().u1(1).u1(0x11).u1(0).u1(0x03).u1(0x0e).u1(0).u1(0).u1(0))
        module.customSection(".debug_info", unit(offset, dwarf64))
        if (strings != null) module.customSection(".debug_str", strings)

        val buffer = module.toByteArray().toCommonByteBuffer()
        val parsed = assertIs<WasmParseSuccess>(WasmParser().parse(buffer.duplicate()))
        val sections = dwarfOutlineSections(WasmDwarfAccessor(parsed.wasmModule as BaseModule), buffer)
        return sections.single { it.name == DWARF_INFO_TAB_NAME }.roots().single().children().single().label
    }

    private fun unit(nameOffset: Long, dwarf64: Boolean): Bytes {
        fun Bytes.offset(value: Long) = if (dwarf64) u4(value).u4(0) else u4(value)

        val content = Bytes().u1(4).u1(0).offset(0).u1(4).u1(1).offset(nameOffset) // version, abbreviations, address size, entry 1
        val length = content.size.toLong()
        val unit = if (dwarf64) Bytes().u4(0xFFFFFFFF).u4(length).u4(0) else Bytes().u4(length)
        return unit.raw(content.toByteArray())
    }
}
