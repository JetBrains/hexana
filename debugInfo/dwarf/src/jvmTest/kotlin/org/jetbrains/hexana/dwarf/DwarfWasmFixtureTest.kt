package org.jetbrains.hexana.dwarf

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Functions, variables, globals, inlined calls and enum values of the clang and rustc modules, compared with `expected.tsv`.
 *
 * Functions that the linker removed are left out on both sides, see `RemovedFunctionTest`.
 */
class DwarfWasmFixtureTest {

    @Test
    fun `functions of the DWARF 5 build without optimization`() = assertFunctions("c-dwarf5-O0")

    @Test
    fun `variables of the DWARF 5 build without optimization`() = assertVariables("c-dwarf5-O0")

    @Test
    fun `globals of the DWARF 5 build without optimization`() = assertGlobals("c-dwarf5-O0")

    @Test
    fun `inlined calls of the DWARF 5 build without optimization`() {
        val expected = WasmDwarfFixtures.expected("c-dwarf5-O0").filter { it.kind == "inlined-call" }
            .map { Triple(it.function, it.name, it.value) }

        assertTrue(expected.isNotEmpty())
        assertEquals(expected, inlinedCalls("c-dwarf5-O0"))
    }

    @Test
    fun `enum values of the DWARF 5 build are signed`() = assertEnumValues("c-dwarf5-O0")

    @Test
    fun `functions of the optimized DWARF 5 build`() = assertFunctions("c-dwarf5-O2")

    @Test
    fun `variables of the optimized DWARF 5 build have names from their origins`() = assertVariables("c-dwarf5-O2")

    @Test
    fun `globals and enum values of the optimized DWARF 5 build`() {
        assertGlobals("c-dwarf5-O2")
        assertEnumValues("c-dwarf5-O2")
    }

    @Test
    fun `two units in one module`() {
        assertFunctions("c-dwarf5-two-units")
        assertVariables("c-dwarf5-two-units")
    }

    @Test
    fun `the DWARF 5 build gives the same facts as the DWARF 4 build`() {
        val dwarf5 = WasmDwarfModule(WasmDwarfFixtures.bytes("c-dwarf5-O0"))
        val dwarf4 = WasmDwarfModule(WasmDwarfFixtures.bytes("c-dwarf4-O0"))

        assertEquals(functions(dwarf4), functions(dwarf5))
        assertEquals(variables(dwarf4), variables(dwarf5))
        assertEquals(enumValues(dwarf4), enumValues(dwarf5))
        assertEnumValues("c-dwarf4-O0")
    }

    @Test
    fun `variadic template of the DWARF 4 build`() {
        assertFunctions("cpp-dwarf4-variadic")
        assertVariables("cpp-dwarf4-variadic")
        assertGlobals("cpp-dwarf4-variadic")
    }

    @Test
    fun `functions and variables of code from a header`() {
        assertFunctions("c-dwarf5-header")
        assertVariables("c-dwarf5-header")
        assertGlobals("c-dwarf5-header")
    }

    @Test
    fun `functions and variables of the Rust crate`() {
        assertFunctions("rust-dwarf5")
        assertVariables("rust-dwarf5")
    }

    /** File and line of every row, also of code that comes from a header and of Rust, whose tables do not set the file. */
    @Test
    fun `line rows are those of the dumps`() {
        for (fixture in WasmDwarfFixtures.expected().map { it.fixture }.distinct()) {
            val module = WasmDwarfModule(WasmDwarfFixtures.bytes(fixture))
            val rows = with(DwarfSourceLocationResolver(module.accessor)) { module.buffer.resolveLineTableLocations() }
                .filter { it.sequenceStart < REMOVED } // llvm-dwarfdump does not print the others
                .map { "0x${it.offset.toString(16)} ${it.sourceLocation.file.substringAfterLast('/')}:${it.sourceLocation.line}" }
            val dump = DwarfDumpText(Files.readAllLines(WasmDwarfFixtures.wasmDir.resolve("$fixture.dwarfdump.txt")))
            val expected = dump.rows.filter { !it.endOfSequence && it.line > 0 }.sortedBy { it.address }
                .map { "0x${it.address.toString(16)} ${it.file}:${it.line}" }

            assertTrue(expected.isNotEmpty(), fixture)
            assertEquals(expected, rows, fixture)
        }
    }

    private fun assertFunctions(fixture: String) {
        val expected = WasmDwarfFixtures.expected(fixture).filter { it.kind == "function" && it.value != "removed" }
            .map { "${it.function} ${it.value}" }.sorted()

        assertTrue(expected.isNotEmpty())
        assertEquals(expected, functions(WasmDwarfModule(WasmDwarfFixtures.bytes(fixture))))
    }

    /** Variables of inlined calls count for the function that contains the call. */
    private fun assertVariables(fixture: String) {
        val expected = WasmDwarfFixtures.expected(fixture).filter { it.kind == "variable" || it.kind == "inlined-variable" }
            .map { "${it.function.substringBefore('/')}: ${it.name} ${it.value.replace("none", "unread")}" }.sorted()

        assertTrue(expected.isNotEmpty())
        assertEquals(expected, variables(WasmDwarfModule(WasmDwarfFixtures.bytes(fixture))))
    }

    private fun assertGlobals(fixture: String) {
        val expected = WasmDwarfFixtures.expected(fixture).filter { it.kind == "global" }.map { "${it.name} ${it.value}" }.sorted()

        assertTrue(expected.isNotEmpty())
        val globals = WasmDwarfModule(WasmDwarfFixtures.bytes(fixture)).globals()
        assertEquals(expected, globals.map { "${it.name} ${it.location.asFact()}" }.sorted())
    }

    private fun assertEnumValues(fixture: String) {
        val expected = WasmDwarfFixtures.expected(fixture).filter { it.kind == "enum-value" }.map { it.value.toInt() }

        assertTrue(expected.isNotEmpty())
        assertEquals(expected, enumValues(WasmDwarfModule(WasmDwarfFixtures.bytes(fixture))))
    }

    private fun functions(module: WasmDwarfModule): List<String> = module.linkedFunctions()
        .map { "${it.name} 0x${it.lowPc!!.toString(16)}-0x${it.highPc!!.toString(16)} ${it.frameBase.asFact()}" }.sorted()

    private fun variables(module: WasmDwarfModule): List<String> = module.linkedFunctions()
        .flatMap { function -> function.variables.map { "${function.name}: ${it.name} ${it.location.asFact()}" } }.sorted()

    private fun enumValues(module: WasmDwarfModule): List<Int?> = module.dies().filter { it.tag == Tag.DW_TAG_enumerator }
        .map { die -> die.attributes.single { it.attribute.name == Attribute.DW_AT_const_value }.intValue }

    /** Function, inlined function and call line of every inlined call, found by asking for each address of each function. */
    private fun inlinedCalls(fixture: String): List<Triple<String?, String?, String>> {
        val module = WasmDwarfModule(WasmDwarfFixtures.bytes(fixture))
        val extractor = DwarfInlineFrameExtractor(module.accessor)
        return module.linkedFunctions().flatMap { function ->
            (function.lowPc!! until function.highPc!!)
                .flatMap { offset -> with(extractor) { module.buffer.inlinedFramesAt(offset) } }
                .map { Triple(function.name, it.name, it.callLine.toString()) }
                .distinct()
        }
    }
}

/** Address that the linker writes for functions it removed. */
private const val REMOVED = 0xffffffffuL

/** Functions with an address in the module; the linker writes 0xFFFFFFFF or 0 for those it removed. */
internal fun WasmDwarfModule.linkedFunctions(): List<DwarfSubprogramInfo> = subprograms().filter { (it.lowPc ?: 0) > 0 }
