package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.BaseModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pins the DWARF outline both editors render from.
 *
 * The label strings are asserted rather than merely smoke-tested because they are the whole point
 * of the shared model: the IntelliJ tree and the VS Code tree must show the same text, and search
 * matches against exactly these strings.
 */
class DwarfOutlineTest {

    /** A fixture from another module's test data; the test runs with the module dir as cwd. */
    private fun fixture(relativePath: String): File =
        File(relativePath).also { assertTrue(it.exists(), "test fixture must exist: ${it.absolutePath}") }

    private fun sections(): Pair<List<DwarfOutlineSection>, org.jetbrains.hexana.io.CommonByteBuffer> {
        val bytes = fixture("../ui-driver-tests/testData/projects/hexana_wasm_project/debug-add.wasm").readBytes()
        val buffer = bytes.toCommonByteBuffer()
        val parsed = WasmParser().parse(buffer.duplicate().position(0))
        val module = assertNotNull(parsed as? WasmParseSuccess, "fixture must parse").wasmModule
        val accessor = WasmDwarfAccessor(module as BaseModule)
        return dwarfOutlineSections(accessor, buffer) to buffer
    }

    private fun section(name: String): List<DwarfOutlineNode> {
        val (sections, _) = sections()
        return assertNotNull(sections.find { it.name == name }, "$name must have an outline").roots()
    }

    private fun walk(roots: List<DwarfOutlineNode>): List<DwarfOutlineNode> = buildList {
        fun visit(node: DwarfOutlineNode) {
            add(node)
            node.children().forEach(::visit)
        }
        roots.forEach(::visit)
    }

    @Test
    fun `all three dwarf sections are outlined in tab order`() {
        val (sections, _) = sections()
        assertEquals(
            listOf(DWARF_ABBREV_TAB_NAME, DWARF_INFO_TAB_NAME, DWARF_LINE_TAB_NAME),
            sections.map { it.name },
        )
    }

    @Test
    fun `abbrev rows carry the entry number, tag and children flag`() {
        val roots = section(DWARF_ABBREV_TAB_NAME)
        assertTrue(roots.isNotEmpty(), "expected at least one abbrev table")
        assertTrue(
            roots.first().label.startsWith("Compilation Unit @ 0x"),
            "unexpected abbrev root label: ${roots.first().label}",
        )

        val entry = assertNotNull(roots.first().children().firstOrNull(), "expected an abbrev entry")
        assertTrue(
            Regex("""^\[\d+] DW_TAG_\w+ {2}DW_CHILDREN_(yes|no)$""").matches(entry.label),
            "unexpected abbrev entry label: ${entry.label}",
        )
        assertNotNull(entry.offset, "abbrev entries navigate to their bytes")
    }

    /** Guards `Form.toString()`: without it these rows read `Form$DW_FORM_strp@1b6d`. */
    @Test
    fun `abbrev attribute rows name the attribute and its form`() {
        val attributes = walk(section(DWARF_ABBREV_TAB_NAME)).filter { it.label.contains("DW_FORM_") }
        assertTrue(attributes.isNotEmpty(), "expected abbrev attribute rows")
        // `DW_AT_user_defined(2136)` is Attribute.toString()'s rendering of an unknown attribute.
        val shape = Regex("""^(DW_AT_\w+|DW_AT_user_defined\([0-9a-f]+\)) DW_FORM_\w+( = [0-9a-f]+)?$""")
        val malformed = attributes.filterNot { shape.matches(it.label) }
        assertTrue(malformed.isEmpty(), "unexpected attribute labels: ${malformed.map { it.label }}")
    }

    @Test
    fun `info rows name the tag and resolve strp strings`() {
        val roots = section(DWARF_INFO_TAB_NAME)
        assertTrue(roots.isNotEmpty(), "expected at least one compilation unit")
        assertTrue(
            Regex("""^DW_TAG_\w+ @ 0x[0-9a-f]+$""").matches(roots.first().label),
            "unexpected DIE label: ${roots.first().label}",
        )

        val resolved = walk(roots).filter { it.label.contains("DW_FORM_strp") }
        assertTrue(resolved.isNotEmpty(), "fixture is expected to use DW_FORM_strp")
        val unresolved = resolved.filter { it.label.endsWith("'Unknown string'") }
        assertTrue(unresolved.isEmpty(), "every strp offset should resolve: ${unresolved.map { it.label }}")
    }

    /** The expected text comes from the list of all strings in the section, not from a lookup by offset. */
    @Test
    fun `strp rows show the entry of the string table at their offset`() {
        val row = Regex("""DW_AT_\S+ DW_FORM_strp (\d+): '(.*)'""", RegexOption.DOT_MATCHES_ALL)
        for (fixture in listOf("c-dwarf4-O0", "cpp-dwarf4-variadic", "dwarf-memvars", "dwarf-types")) {
            val module = Module(fixture)
            val strings = module.strings()
            val labels = walk(module.outline(DWARF_INFO_TAB_NAME)).map { it.label }.filter { "DW_FORM_strp " in it }

            assertTrue(labels.isNotEmpty(), "$fixture is expected to use DW_FORM_strp")
            for (label in labels) {
                val (offset, text) = assertNotNull(row.matchEntire(label), label).destructured
                assertEquals(strings[offset.toUInt()] ?: "Unknown string", text, "$fixture: $label")
            }
        }
    }

    /**
     * Regression: these rows used to carry `DieField.attribute.offset`, which is the shared
     * `.debug_abbrev` declaration - so clicking an attribute jumped into the wrong section, and
     * every DIE sharing an abbrev code jumped to the same bytes.
     */
    @Test
    fun `info attribute rows address their own bytes inside debug_info`() {
        val bytes = fixture("../ui-driver-tests/testData/projects/hexana_wasm_project/debug-add.wasm").readBytes()
        val buffer = bytes.toCommonByteBuffer()
        val parsed = WasmParser().parse(buffer.duplicate().position(0))
        val module = assertNotNull(parsed as? WasmParseSuccess, "fixture must parse").wasmModule
        val accessor = WasmDwarfAccessor(module as BaseModule)
        val info = assertNotNull(accessor.debugInfoSection(), "fixture must have .debug_info")
        val abbrev = assertNotNull(accessor.debugAbbrevSection(), "fixture must have .debug_abbrev")

        val infoRange = info.contentOffset until (info.contentOffset + info.contentSize)
        val abbrevRange = abbrev.contentOffset until (abbrev.contentOffset + abbrev.contentSize)

        val roots = dwarfOutlineSections(accessor, buffer)
            .first { it.name == DWARF_INFO_TAB_NAME }
            .roots()
        val addressable = walk(roots).filter { it.label.startsWith("DW_AT_") && it.offset != null }
        assertTrue(addressable.isNotEmpty(), "expected navigable attribute rows")

        val outside = addressable.filterNot { it.offset!! in infoRange }
        assertTrue(outside.isEmpty(), "attribute rows must point inside .debug_info: ${outside.map { it.label to it.offset }}")
        assertTrue(
            addressable.none { it.offset!! in abbrevRange },
            "attribute rows must not point into .debug_abbrev",
        )
    }

    /** Distinct DIEs must address distinct bytes; the shared abbrev declaration collapsed them. */
    @Test
    fun `attribute rows of different DIEs address different bytes`() {
        val offsets = walk(section(DWARF_INFO_TAB_NAME))
            .filter { it.label.startsWith("DW_AT_") }
            .mapNotNull { it.offset }
        assertTrue(offsets.size > 1, "need several attribute rows to compare")
        assertEquals(offsets.size, offsets.toSet().size, "each attribute row must have its own offset")
    }

    @Test
    fun `line units expose their header fields and a line program`() {
        val roots = section(DWARF_LINE_TAB_NAME)
        assertTrue(roots.isNotEmpty(), "expected at least one line unit")
        assertTrue(roots.first().label.startsWith("debug line ["), "unexpected unit label: ${roots.first().label}")

        val rows = roots.first().children().map { it.label }
        assertTrue(rows.any { it.startsWith("version: ") }, "expected a version row, got $rows")
        assertTrue(rows.contains("standard_opcode_lengths"), "expected the opcode-lengths node, got $rows")
        assertTrue(rows.contains("line_program"), "expected the line-program node, got $rows")
    }

    /**
     * `.debug_line` rows were unreachable before the shared model: the IntelliJ click handler
     * matched on DIE types that tree never contained, so no row navigated anywhere.
     */
    @Test
    fun `line program opcodes navigate to their bytes`() {
        val program = assertNotNull(
            walk(section(DWARF_LINE_TAB_NAME)).find { it.label == "line_program" },
            "expected a line_program node",
        )
        val opcodes = program.children()
        assertTrue(opcodes.isNotEmpty(), "expected decoded opcodes")
        opcodes.forEach {
            assertNotNull(it.offset, "opcode row must be addressable: ${it.label}")
            assertTrue(it.size > 0, "opcode row must have a size: ${it.label}")
        }
    }

    @Test
    fun `node ids are unique across the whole tree, not just among siblings`() {
        for (name in listOf(DWARF_ABBREV_TAB_NAME, DWARF_INFO_TAB_NAME, DWARF_LINE_TAB_NAME)) {
            val ids = walk(section(name)).map { it.id }
            assertEquals(ids.size, ids.toSet().size, "$name has duplicate node ids")
        }
    }

    @Test
    fun `search reaches rows inside collapsed subtrees and can reveal them`() {
        val roots = section(DWARF_INFO_TAB_NAME)
        val index = dwarfSearchIndex(roots)
        assertTrue(index.size > roots.size, "the index must cover more than the roots")

        val matches = index.idsMatching("DW_AT_name")
        assertTrue(matches.isNotEmpty(), "expected DW_AT_name rows")

        // A match below the root is only useful if the host can open its way down to it.
        val nested = assertNotNull(
            matches.firstOrNull { index.ancestorsOf(it).isNotEmpty() },
            "expected a match below the root",
        )
        val ancestors = index.ancestorsOf(nested)
        assertTrue(ancestors.contains(roots.first().id), "the ancestor chain must reach a root: $ancestors")
    }

    // DWARF 5 and data that cannot be read

    @Test
    fun `string indexes of DWARF 5 show the string`() {
        val labels = walk(outline("c-dwarf5-O0", DWARF_INFO_TAB_NAME)).map { it.label }.filter { "DW_FORM_strx" in it }

        assertTrue(labels.any { Regex("""DW_AT_name DW_FORM_strx1 \d+: 'add'""").matches(it) }, "$labels")
        val malformed = labels.filterNot { Regex("""DW_AT_\w+ DW_FORM_strx\d? \d+: '.+'""").matches(it) }
        assertTrue(malformed.isEmpty(), "$malformed")
    }

    @Test
    fun `string indexes that cannot be resolved say so`() {
        val labels = walk(outline("broken/string-index", DWARF_INFO_TAB_NAME)).map { it.label }.filter { "DW_FORM_strx" in it }

        assertTrue(labels.any { it.startsWith("DW_AT_name DW_FORM_strx1 ") }, "$labels")
        val malformed = labels.filterNot { Regex("""DW_AT_\w+ DW_FORM_strx\d? \d+: index not resolved""").matches(it) }
        assertTrue(malformed.isEmpty(), "$malformed")
    }

    @Test
    fun `an unknown tag shows its code`() {
        val abbreviations = walk(outline("broken/unknown-tag", DWARF_ABBREV_TAB_NAME)).map { it.label }
        assertEquals(1, abbreviations.count { Regex("""\[\d+] DW_TAG_unknown\(0x7f\) {2}DW_CHILDREN_no""").matches(it) })

        // Both enumerators.
        val entries = walk(outline("broken/unknown-tag", DWARF_INFO_TAB_NAME)).map { it.label }
        assertEquals(2, entries.count { Regex("""DW_TAG_unknown\(0x7f\) @ 0x[0-9a-f]+""").matches(it) })
    }

    @Test
    fun `an unknown form shows its code in the abbreviations`() {
        val labels = walk(outline("broken/unsupported-form", DWARF_ABBREV_TAB_NAME)).map { it.label }

        assertTrue("DW_AT_ranges DW_FORM_unknown(0x7e)" in labels, "$labels")
    }

    @Test
    fun `an unread unit has a row after the readable one`() {
        val module = Module("broken/one-unit-unsupported")
        val roots = module.outline(DWARF_INFO_TAB_NAME)
        val header = module.secondUnit(module.infoStart)

        assertEquals(2, roots.size, "${roots.map { it.label }}")
        assertEquals("cu/0", roots[0].id)
        assertTrue(roots[0].label.startsWith("DW_TAG_compile_unit @ 0x"), roots[0].label)
        assertFailure(roots[1], "Unit @ 0x${header.toString(16)} could not be decoded: unsupported form 0x7e", header)
        assertEquals(12, roots[1].size)
    }

    @Test
    fun `an unread unit has a row before the readable one`() {
        val version = 4
        val module = Module("c-dwarf5-two-units") { bytes, start -> bytes[start.info + version] = 9 }
        val roots = module.outline(DWARF_INFO_TAB_NAME)

        assertEquals(2, roots.size, "${roots.map { it.label }}")
        assertFailure(roots[0], "Unit @ 0x${module.infoStart.toString(16)} could not be decoded", module.infoStart)
        assertTrue(roots[1].label.startsWith("DW_TAG_compile_unit @ 0x"), roots[1].label)
    }

    @Test
    fun `a stopped scan says that the rest was not decoded`() {
        val module = Module("broken/scan-stopped")
        val roots = module.outline(DWARF_INFO_TAB_NAME)
        // The length of the second unit is wrong, that of the first one is not.
        val rest = module.secondUnit(module.infoStart)

        assertEquals(2, roots.size, "${roots.map { it.label }}")
        assertFailure(roots[1], "Data from 0x${rest.toString(16)} to the end of .debug_info could not be decoded", rest)
    }

    @Test
    fun `an unread line table has a row after the readable one`() {
        val module = Module("broken/one-line-table")
        val roots = module.outline(DWARF_LINE_TAB_NAME)
        val header = module.secondUnit(module.lineStart)
        val offset = (header - module.lineStart).toHexString()

        assertEquals("debug line [00000000]", roots.first().label)
        assertEquals(2, roots.size, "${roots.map { it.label }}")
        assertFailure(roots[1], "debug line [$offset] could not be decoded", header)
    }

    @Test
    fun `a stopped scan of the line tables says that the rest was not decoded`() {
        val module = Module("c-dwarf5-two-units") { bytes, start ->
            val second = start.line + 4 + int(bytes, start.line)
            bytes[second + 3] = 0x7f
        }
        val roots = module.outline(DWARF_LINE_TAB_NAME)
        val rest = module.secondUnit(module.lineStart)

        assertEquals(2, roots.size, "${roots.map { it.label }}")
        val offset = (rest - module.lineStart).toHexString()
        assertFailure(roots[1], "Data from [$offset] to the end of .debug_line could not be decoded", rest)
    }

    @Test
    fun `if nothing can be read there are only rows of failures`() {
        for ((fixture, tab) in listOf("broken/unsupported-form" to DWARF_INFO_TAB_NAME, "broken/line-table" to DWARF_LINE_TAB_NAME)) {
            val root = outline(fixture, tab).single()
            assertTrue(root.id.startsWith("failed/"), root.id)
            assertTrue("could not be decoded" in root.label, root.label)
        }
    }

    @Test
    fun `search finds the rows of failures`() {
        val roots = outline("broken/one-unit-unsupported", DWARF_INFO_TAB_NAME)

        assertTrue(roots.last().id.startsWith("failed/"), roots.last().id)
        assertEquals(listOf(roots.last().id), dwarfSearchIndex(roots).idsMatching("could not be decoded"))
    }

    private fun assertFailure(node: DwarfOutlineNode, label: String, offset: Int) {
        assertEquals(label, node.label)
        assertTrue(node.id.startsWith("failed/"), node.id)
        assertEquals(offset, node.offset)
        assertTrue(node.size >= 4, "a click selects the header")
        assertTrue(!node.hasChildren)
    }

    private fun outline(fixture: String, tab: String): List<DwarfOutlineNode> = Module(fixture).outline(tab)

    /** Positions of the content of `.debug_info` and `.debug_line`. */
    private class Starts(val info: Int, val line: Int)

    private class Module(fixture: String, change: (ByteArray, Starts) -> Unit = { _, _ -> }) {
        private val bytes = WasmDebugFixtures.bytes(fixture)
        val infoStart = assertNotNull(accessor().debugInfoSection()).contentOffset
        val lineStart = assertNotNull(accessor().debugLineSection()).contentOffset

        init {
            change(bytes, Starts(infoStart, lineStart))
        }

        /** Position behind the 32-bit unit that starts at [first]. */
        fun secondUnit(first: Int): Int = first + 4 + int(bytes, first)

        fun outline(tab: String): List<DwarfOutlineNode> =
            dwarfOutlineSections(accessor(), bytes.toCommonByteBuffer()).single { it.name == tab }.roots()

        /** Every string of `.debug_str` by the offset where it starts. */
        fun strings(): Map<UInt, String> {
            val buffer = bytes.toCommonByteBuffer()
            val entries = with(assertNotNull(accessor().debugInfoSection())) { buffer.getStringTable() }
            return entries.associate { entry -> entry.originalOffset to with(entry) { buffer.str() } }
        }

        private fun accessor(): WasmDwarfAccessor {
            val parsed = assertNotNull(WasmParser().parse(bytes.toCommonByteBuffer()) as? WasmParseSuccess)
            return WasmDwarfAccessor(parsed.wasmModule as BaseModule)
        }
    }

    @Test
    fun `search is case insensitive`() {
        val index = dwarfSearchIndex(section(DWARF_ABBREV_TAB_NAME))
        assertEquals(index.idsMatching("dw_form_strp"), index.idsMatching("DW_FORM_strp"))
    }
}

private fun int(bytes: ByteArray, at: Int): Int = (0..3).sumOf { (bytes[at + it].toInt() and 0xff) shl (8 * it) }
