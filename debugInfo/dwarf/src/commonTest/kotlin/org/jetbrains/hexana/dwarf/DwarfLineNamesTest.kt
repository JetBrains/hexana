package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private const val FORM_DATA2 = 0x05
private const val FORM_STRING = 0x08
private const val FORM_DATA1 = 0x0b
private const val FORM_STRP = 0x0e
private const val FORM_UDATA = 0x0f
private const val FORM_LINE_STRP = 0x1f

/**
 * File and directory names of line tables in every string form of the DWARF 5 header
 * (sections 6.2.4 and 7.5.5 of the standard).
 *
 * Locations are read with `resolveLocations()`: unlike `resolveLineTableLocations()` it does not
 * catch exceptions per row, so these tests also show that one bad name does not lose the whole file.
 */
class DwarfLineNamesTest {

    @Test
    fun `v5 names stored inline resolve without string sections`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_STRING, inline("/work/src")),
                files = Names(FORM_STRING, inline("main.c")),
            ),
        )

        assertEquals(listOf(0x10uL to "/work/src/main.c"), data.locations())
    }

    /** The standard starts the file register at 1 in every version, although version 5 counts files from 0 (section 6.2.2). */
    @Test
    fun `sequence that does not set the file starts with file 1`() {
        val rows = listOf(Row(0x10u, file = null), Row(0x20u, file = 0, endsSequence = true), Row(0x30u, file = null))
        val v5 = dwarfData(
            v5Unit(
                directories = Names(FORM_STRING, inline("src")),
                files = Names(FORM_STRING, inline("main.c"), inline("other.h")),
                rows = rows,
            ),
        )
        val v4 = dwarfData(v4Unit(files = listOf("main.c" to 0, "other.h" to 0), rows = rows.filter { it.file == null }))

        assertEquals(listOf(0x10uL to "src/other.h", 0x20uL to "src/main.c", 0x30uL to "src/other.h"), v5.locations())
        assertEquals(listOf(0x10uL to "main.c", 0x30uL to "main.c"), v4.locations())
    }

    @Test
    fun `v5 strp names are read from debug_str`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_STRP, uint32(0)),
                files = Names(FORM_STRP, uint32(4)),
            ),
            debugStr = strings("src", "right.c"),
            debugLineStr = strings("bad", "wrong.c"),
        )

        assertEquals(listOf(0x10uL to "src/right.c"), data.locations())
    }

    @Test
    fun `v5 line_strp names are read from debug_line_str`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_LINE_STRP, uint32(0)),
                files = Names(FORM_LINE_STRP, uint32(4)),
            ),
            debugStr = strings("bad", "wrong.c"),
            debugLineStr = strings("src", "right.c"),
        )

        assertEquals(listOf(0x10uL to "src/right.c"), data.locations())
    }

    @Test
    fun `file name offset equal to the section size skips only the rows of that file`() {
        assertOnlySecondFileResolves(names = strings("src", "good.c"), badOffset = 11)
    }

    @Test
    fun `file name offset above Int MAX_VALUE skips only the rows of that file`() {
        assertOnlySecondFileResolves(names = strings("src", "good.c"), badOffset = 0x80000004u.toInt())
    }

    @Test
    fun `file name without terminator inside the section skips only the rows of that file`() {
        assertOnlySecondFileResolves(names = strings("src", "good.c") + ascii("open"), badOffset = 11)
    }

    /** Checks both offset forms, with other bytes after the string section and with the section at the end of the buffer. */
    private fun assertOnlySecondFileResolves(names: List<Int>, badOffset: Int) {
        for (form in listOf(FORM_STRP, FORM_LINE_STRP)) {
            for (tail in listOf(emptyList(), strings("outside"))) {
                val data = dwarfData(
                    v5Unit(
                        directories = Names(form, uint32(0)),
                        files = Names(form, uint32(badOffset), uint32(4)),
                        rows = listOf(Row(0x10u, file = 0), Row(0x20u, file = 1)),
                    ),
                    debugStr = names.takeIf { form == FORM_STRP },
                    debugLineStr = names.takeIf { form == FORM_LINE_STRP },
                    tail = tail,
                )

                assertEquals(
                    listOf(0x20uL to "src/good.c"),
                    data.locations(),
                    "form 0x${form.toString(16)}, ${tail.size} bytes after the section",
                )
            }
        }
    }

    @Test
    fun `unreadable directory name leaves the file name alone`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_STRP, uint32(100)),
                files = Names(FORM_STRP, uint32(0)),
            ),
            debugStr = strings("main.c"),
        )

        assertEquals(listOf(0x10uL to "main.c"), data.locations())
    }

    @Test
    fun `directory index out of range leaves the file name alone`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_STRP, uint32(0)),
                files = Names(FORM_STRP, uint32(4)),
                directoryIndex = listOf(7),
            ),
            debugStr = strings("src", "main.c"),
        )

        assertEquals(listOf(0x10uL to "main.c"), data.locations())
    }

    @Test
    fun `skipped file name forms lose only their unit and consume the right number of bytes`() {
        for (skipped in skippedForms) {
            // All files of one header share the format, so the readable file is in a second unit.
            val data = dwarfData(
                v5Unit(
                    directories = Names(FORM_STRING, inline("src")),
                    files = Names(skipped.code, skipped.value, skipped.value),
                    directoryIndex = listOf(0x2a),
                ),
                v5Unit(
                    directories = Names(FORM_STRING, inline("src")),
                    files = Names(FORM_STRING, inline("good.c")),
                    rows = listOf(Row(0x20u, file = 0)),
                ),
                debugStr = strings("wrong.c", "wrong.c"),
                debugLineStr = strings("wrong.c", "wrong.c"),
            )

            val headers = data.lineHeaders()
            assertEquals(2, headers.size, "${skipped.name}: both headers are read")
            val header = assertIs<DwarfLineUnitHeader.Dwarf32LineUnitHeader.V5>(headers.first())
            assertEquals(
                listOf<Any?>(0x2aL, 0x2aL),
                header.fileNames.map { entries ->
                    entries.find { it.formatName == LineNumberHeaderEntryFormatName.DW_LNCT_directory_index }?.value
                },
                "${skipped.name}: the values after the name are read from the right position",
            )
            assertEquals(listOf(0x20uL to "src/good.c"), data.locations(), skipped.name)
        }
    }

    @Test
    fun `skipped directory name forms leave the file name alone`() {
        for (skipped in skippedForms) {
            val data = dwarfData(
                v5Unit(
                    directories = Names(skipped.code, skipped.value, skipped.value),
                    files = Names(FORM_STRING, inline("first.c"), inline("second.c")),
                    rows = listOf(Row(0x10u, file = 0), Row(0x20u, file = 1)),
                ),
                debugStr = strings("wrong", "wrong"),
                debugLineStr = strings("wrong", "wrong"),
            )

            assertEquals(listOf(0x10uL to "first.c", 0x20uL to "second.c"), data.locations(), skipped.name)
        }
    }

    @Test
    fun `directory index in udata`() = assertDirectoryIndexForm(FORM_UDATA, listOf(1))

    @Test
    fun `directory index in data1`() = assertDirectoryIndexForm(FORM_DATA1, listOf(1))

    @Test
    fun `directory index in data2`() = assertDirectoryIndexForm(FORM_DATA2, listOf(1, 0))

    private fun assertDirectoryIndexForm(form: Int, index: List<Int>) {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_LINE_STRP, uint32(0), uint32(6)),
                files = Names(FORM_LINE_STRP, uint32(16)),
                directoryIndexForm = form,
                directoryIndex = index,
            ),
            debugLineStr = strings("/work", "/work/src", "main.c"),
        )

        assertEquals(listOf(0x10uL to "/work/src/main.c"), data.locations())
    }

    @Test
    fun `file index out of range skips only its rows`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_LINE_STRP, uint32(0)),
                files = Names(FORM_LINE_STRP, uint32(4)),
                rows = listOf(Row(0x10u, file = 9), Row(0x20u, file = 0)),
            ),
            debugLineStr = strings("src", "main.c"),
        )

        assertEquals(listOf(0x20uL to "src/main.c"), data.locations())
    }

    @Test
    fun `v4 directory index out of range does not lose the other rows`() {
        val data = dwarfData(
            v4Unit(
                directories = listOf("src"),
                files = listOf("bad.c" to 5, "good.c" to 1),
                rows = listOf(Row(0x10u, file = 1), Row(0x20u, file = 2)),
            ),
        )

        assertEquals(listOf(0x10uL to "bad.c", 0x20uL to "src/good.c"), data.locations())
    }

    @Test
    fun `inlined frame of a v5 unit has the call site file`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(FORM_LINE_STRP, uint32(0)),
                files = Names(FORM_LINE_STRP, uint32(10), uint32(17)),
            ),
            debugLineStr = strings("/work/src", "main.c", "other.c"),
        )

        val frames = with(DwarfInlineFrameExtractor(data.accessor)) { data.buffer.inlinedFramesAt(INLINED_PC) }

        val frame = frames.single()
        assertEquals("/work/src/main.c", frame.callFile)
        assertEquals(CALL_LINE, frame.callLine)
    }

    @Test
    fun `unit with an unknown form code does not hide the next unit`() {
        val data = dwarfData(
            v5Unit(
                directories = Names(0x7f, uint32(0)),
                files = Names(FORM_LINE_STRP, uint32(4)),
            ),
            v5Unit(
                directories = Names(FORM_LINE_STRP, uint32(0)),
                files = Names(FORM_LINE_STRP, uint32(4)),
                rows = listOf(Row(0x20u, file = 0)),
            ),
            debugLineStr = strings("src", "main.c"),
        )

        assertEquals(listOf(0x20uL to "src/main.c"), data.locations())
    }

    @Test
    fun `compilation directory offset outside debug_str does not lose the rows`() {
        val debugStr = strings("/work")
        val data = dwarfData(
            v4Unit(
                files = listOf("main.c" to 0),
                compDirForm = FORM_STRP,
                compDir = uint32(debugStr.size),
            ),
            debugStr = debugStr,
        )

        assertEquals(listOf(0x10uL to "main.c"), data.locations())
    }

    @Test
    fun `compilation directory in line_strp is read from debug_line_str`() {
        val data = dwarfData(
            v4Unit(
                files = listOf("main.c" to 0),
                compDirForm = FORM_LINE_STRP,
                compDir = uint32(0),
            ),
            debugStr = strings("/wrong"),
            debugLineStr = strings("/work"),
        )

        assertEquals(listOf(0x10uL to "/work/main.c"), data.locations())
    }
}

/** A form that Hexana does not resolve in line tables, with the bytes the standard gives it in DWARF32. */
private class SkippedForm(val name: String, val code: Int, val value: List<Int>)

private val skippedForms = listOf(
    SkippedForm("DW_FORM_strx", 0x1a, listOf(0x81, 0x01)),
    SkippedForm("DW_FORM_strx1", 0x25, listOf(0x01)),
    SkippedForm("DW_FORM_strx2", 0x26, listOf(0x01, 0x00)),
    SkippedForm("DW_FORM_strx3", 0x27, listOf(0x01, 0x00, 0x00)),
    SkippedForm("DW_FORM_strx4", 0x28, listOf(0x01, 0x00, 0x00, 0x00)),
    SkippedForm("DW_FORM_strp_sup", 0x1d, listOf(0x01, 0x00, 0x00, 0x00)),
)

/** Encoded [values] of a name column, all in the form with code [form]. */
private class Names(val form: Int, vararg val values: List<Int>)

/** Without a [file] the program does not set one. */
private class Row(val address: UInt, val file: Int?, val endsSequence: Boolean = false)

/** A line table unit and the `DW_AT_comp_dir` of the compilation unit that refers to it. */
private class LineUnit(
    val bytes: List<Int>,
    val compDirForm: Int = FORM_STRING,
    val compDir: List<Int> = inline(""),
)

private const val INLINED_PC = 0x44
private const val CALL_LINE = 23

private fun v5Unit(
    directories: Names,
    files: Names,
    directoryIndexForm: Int = FORM_UDATA,
    directoryIndex: List<Int> = listOf(0),
    rows: List<Row> = listOf(Row(0x10u, file = 0)),
): LineUnit {
    val header = buildList {
        addProgramParameters()
        addAll(listOf(1, 0x01, directories.form)) // directory format: DW_LNCT_path
        add(directories.values.size)
        directories.values.forEach { addAll(it) }
        addAll(listOf(2, 0x01, files.form, 0x02, directoryIndexForm)) // file format: DW_LNCT_path, DW_LNCT_directory_index
        add(files.values.size)
        files.values.forEach {
            addAll(it)
            addAll(directoryIndex)
        }
    }
    return LineUnit(
        withLength(
            listOf(5, 0) + // version
                listOf(8, 0) + // address_size, segment_selector_size
                uint32(header.size) + header + lineProgram(rows)
        )
    )
}

private fun v4Unit(
    directories: List<String> = emptyList(),
    files: List<Pair<String, Int>>,
    rows: List<Row> = listOf(Row(0x10u, file = 1)),
    compDirForm: Int = FORM_STRING,
    compDir: List<Int> = inline(""),
): LineUnit {
    val header = buildList {
        addProgramParameters()
        directories.forEach { addStringZ(it) }
        add(0)
        files.forEach { (name, directoryIndex) ->
            addStringZ(name)
            addAll(listOf(directoryIndex, 0, 0)) // directory index, modification time, size
        }
        add(0)
    }
    return LineUnit(withLength(listOf(4, 0) + uint32(header.size) + header + lineProgram(rows)), compDirForm, compDir)
}

private fun MutableList<Int>.addProgramParameters() {
    addAll(listOf(1, 1, 1, 0xfb, 0x0e)) // instruction length, operations, is_stmt, line_base = -5, line_range
    addAll(listOf(5, 0, 1, 1, 1)) // opcode_base and lengths of copy, advance_pc, advance_line, set_file
}

private fun lineProgram(rows: List<Row>): List<Int> = rows.flatMap { row ->
    row.file?.let { listOf(0x04, it) }.orEmpty() + // DW_LNS_set_file
        dwarfSetAddressProgram(row.address.toULong()).map { it.toUByte().toInt() } +
        if (row.endsSequence) listOf(0, 1, 1) else emptyList() // DW_LNE_end_sequence
}

private fun withLength(body: List<Int>): List<Int> = uint32(body.size) + body

private fun ascii(value: String): List<Int> = value.map { it.code }

private fun inline(value: String): List<Int> = ascii(value) + 0

private fun strings(vararg values: String): List<Int> = values.flatMap { inline(it) }

private class DwarfData(val buffer: CommonByteBuffer, val accessor: DwarfAccessor) {
    fun lineHeaders(): List<DwarfLineUnitHeader<*>> = with(accessor.debugLineSection()!!) { buffer.scanLineTable() }

    /** Address and file of every row, in address order. */
    fun locations(): List<Pair<ULong, String>> =
        with(DwarfSourceLocationResolver(accessor)) { buffer.resolveLocations() }
            .map { it.offset to it.sourceLocation.file }
}

/**
 * Lays out `.debug_info`, `.debug_abbrev`, `.debug_line` and the given string sections, `.debug_str` last,
 * followed by [tail]. Every unit gets a compilation unit that covers all rows and has one inlined call,
 * with `DW_AT_call_file` = 0, at [INLINED_PC].
 */
private fun dwarfData(
    vararg units: LineUnit,
    debugStr: List<Int>? = null,
    debugLineStr: List<Int>? = null,
    tail: List<Int> = emptyList(),
): DwarfData {
    val info = mutableListOf<Int>()
    val abbrev = mutableListOf<Int>()
    val line = mutableListOf<Int>()
    units.forEach { unit ->
        info += compilationUnit(abbrevOffset = abbrev.size, lineOffset = line.size, compDir = unit.compDir)
        abbrev += abbreviations(unit.compDirForm)
        line += unit.bytes
    }
    val bytes = mutableListOf<Int>()
    val ranges = mutableMapOf<String, IntRange>()
    fun place(name: String, content: List<Int>?) {
        if (content == null) return
        ranges[name] = bytes.size until bytes.size + content.size
        bytes += content
    }
    place(".debug_info", info)
    place(".debug_abbrev", abbrev)
    place(".debug_line", line)
    place(".debug_line_str", debugLineStr)
    place(".debug_str", debugStr)
    bytes += tail
    return DwarfData(bytes.map { it.toByte() }.toByteArray().toCommonByteBuffer(), RangesDwarfAccessor(ranges))
}

private fun abbreviations(compDirForm: Int): List<Int> =
    listOf(1, 0x11, 1) + // DW_TAG_compile_unit with children
        listOf(0x10, 0x17, 0x11, 0x01, 0x12, 0x06) + // stmt_list: sec_offset, low_pc: addr, high_pc: data4
        listOf(0x1b, compDirForm, 0, 0) + // comp_dir
        listOf(2, 0x2e, 1, 0x11, 0x01, 0x12, 0x06, 0, 0) + // DW_TAG_subprogram: low_pc, high_pc
        listOf(3, 0x1d, 0, 0x11, 0x01, 0x12, 0x06) + // DW_TAG_inlined_subroutine: low_pc, high_pc
        listOf(0x58, 0x0b, 0x59, 0x0b, 0, 0) + // call_file: data1, call_line: data1
        0 // end of the table

private fun compilationUnit(abbrevOffset: Int, lineOffset: Int, compDir: List<Int>): List<Int> =
    withLength(
        listOf(5, 0, 0x01, 8) + uint32(abbrevOffset) + // version, DW_UT_compile, address_size
            listOf(1) + uint32(lineOffset) + pcRange(0x01, 0xff) + compDir +
            listOf(2) + pcRange(0x40, 0x20) +
            listOf(3) + pcRange(INLINED_PC, 4) + listOf(0, CALL_LINE) +
            List(8) { 0 } // end of both child lists, then padding
    )

private fun pcRange(low: Int, size: Int): List<Int> = uint32(low) + uint32(0) + uint32(size)

private class RangesDwarfAccessor(private val ranges: Map<String, IntRange>) : DwarfAccessor {
    private fun <T> create(name: String, constructor: (Int, Int, DwarfAccessor) -> T): T? =
        ranges[name]?.let { constructor(it.first, it.last - it.first + 1, this) }

    private val lineSection = create(".debug_line", ::DwarfLineSection)
    private val infoSection = create(".debug_info", ::DwarfInfoSection)
    private val abbrevSection = create(".debug_abbrev", ::DwarfAbbrevSection)
    private val strSection = create(".debug_str", ::DwarfStrSection)
    private val lineStrSection = create(".debug_line_str", ::DwarfLineStrSection)

    override fun section(name: String): DwarfSection? = when (name) {
        ".debug_line" -> lineSection
        ".debug_info" -> infoSection
        ".debug_abbrev" -> abbrevSection
        ".debug_str" -> strSection
        ".debug_line_str" -> lineStrSection
        else -> null
    }

    override fun debugLineSection(): DwarfLineSection? = lineSection
    override fun debugInfoSection(): DwarfInfoSection? = infoSection
    override fun debugAbbrevSection(): DwarfAbbrevSection? = abbrevSection
    override fun debugStrSection(): DwarfStringSection? = strSection
    override fun debugAddrSection(): DwarfAddressSection? = null
    override fun debugLocSection(): DwarfLocSection? = null
}
