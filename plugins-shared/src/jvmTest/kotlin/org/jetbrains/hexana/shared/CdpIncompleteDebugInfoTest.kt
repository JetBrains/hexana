package org.jetbrains.hexana.shared

import org.jetbrains.hexana.dwarf.DwarfInlineFrame
import org.jetbrains.hexana.dwarf.UnsupportedDwarfFormException
import org.jetbrains.hexana.shared.HandMadeWasm.Function
import org.jetbrains.hexana.shared.HandMadeWasm.Variable
import org.jetbrains.hexana.shared.WasmDebugInfoPart.INLINED_CALLS
import org.jetbrains.hexana.shared.WasmDebugInfoPart.SOURCE_POSITIONS
import org.jetbrains.hexana.shared.WasmDebugInfoPart.VARIABLES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What stays usable in a Node.js or browser session when a part of the debug info cannot be read. */
class CdpIncompleteDebugInfoTest {

    // What is reported

    @Test
    fun `nothing is missing in intact modules`() {
        val modules = listOf(
            "c-dwarf5-O0", "c-dwarf5-O2", "c-dwarf4-O0", "c-dwarf5-two-units", "c-dwarf5-header", "cpp-dwarf4-variadic", "rust-dwarf5",
        )
        for (module in modules) {
            val load = CdpSourceLocationResolver.load(WasmDebugFixtures.bytes(module))

            assertEquals(emptySet(), load.missing, module)
            assertEquals(0, load.failedUnits, module)
            assertNull(load.firstCause, module)
            assertNotNull(load.resolver, module)
        }
    }

    @Test
    fun `code that the linker removed is not reported`() {
        assertEquals(emptySet(), CdpSourceLocationResolver.load(WasmDebugFixtures.bytes("broken/removed-at-zero")).missing)
    }

    @Test
    fun `an unknown form loses variables and inlined calls`() {
        val load = CdpSourceLocationResolver.load(WasmDebugFixtures.bytes("broken/unsupported-form"))

        assertEquals(setOf(VARIABLES, INLINED_CALLS), load.missing)
        assertEquals(1, load.failedUnits)
        assertEquals(0x7e, assertIs<UnsupportedDwarfFormException>(load.firstCause).code.toInt())
    }

    @Test
    fun `a stopped scan loses variables and inlined calls and keeps the units before it`() {
        val load = CdpSourceLocationResolver.load(WasmDebugFixtures.bytes("broken/scan-stopped"))

        assertEquals(setOf(VARIABLES, INLINED_CALLS), load.missing)
        val resolver = assertNotNull(load.resolver)
        assertTrue(resolver.hasDwarfSubprogram("add"))
        assertFalse(resolver.hasDwarfSubprogram("add_twice"))
    }

    @Test
    fun `names that cannot be found are missing variables`() {
        val session = Session("broken/string-index")

        assertTrue(VARIABLES in session.load.missing)
        val add = WasmDebugFixtures.functions("c-dwarf5-O0").single { it.name == "add" }
        assertEquals(emptyList(), session.resolver.memoryVariablesAt(session.codeStart + add.middle))
        assertTrue(session.resolver.hasUnreadVariables("add", session.codeStart + add.middle))
    }

    @Test
    fun `a module without debug info has no resolver and misses nothing`() {
        val emptyModule = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)
        val load = CdpSourceLocationResolver.load(emptyModule)

        assertNull(load.resolver)
        assertEquals(emptySet(), load.missing)
        assertNull(CdpSourceLocationResolver.create(emptyModule))
    }

    // Unread units

    @Test
    fun `positions do not depend on the unit`() {
        assertSamePositions(intact = Session("c-dwarf5-O0"), broken = Session("broken/unsupported-form"), "c-dwarf5-O0")
    }

    @Test
    fun `lookups without a readable unit give nothing and do not throw`() {
        val session = Session("broken/unsupported-form")
        for (function in WasmDebugFixtures.functions("c-dwarf5-O0")) {
            val address = session.codeStart + function.middle
            assertEquals(emptyList(), session.resolver.memoryVariablesAt(address))
            assertEquals(emptyList(), session.resolver.inlinedFramesAt(address))
            assertEquals(emptyMap(), session.resolver.wasmLocalNames(function.name, address))
            assertEquals(emptyMap(), session.resolver.wasmLocalNames(function.name))
        }
    }

    /** Line 6 of `wasm_second.c` is in the inlined `widen`, which is compiled into two functions of the unread unit. */
    @Test
    fun `a line in two functions of the unread unit keeps an offset in each`() {
        val intact = Session("c-dwarf5-two-units")
        val broken = Session("broken/one-unit-unsupported")

        val offsets = broken.offsets("wasm_second.c", 6)
        assertEquals(intact.offsets("wasm_second.c", 6), offsets)
        val functions = WasmDebugFixtures.functions("c-dwarf5-two-units")
        assertEquals(
            listOf("add_thrice", "add_twice"),
            offsets.map { offset -> functions.single { offset >= it.start && offset < it.end }.name }.sorted(),
        )
        assertEquals(intact.offsets("wasm_debug.c", 21), broken.offsets("wasm_debug.c", 21))
        assertSamePositions(intact, broken, "c-dwarf5-two-units")
    }

    @Test
    fun `a function of the unread unit gets no names of another function`() {
        val session = Session("broken/one-unit-unsupported")
        val (add, twice) = listOf("add", "add_twice")
            .map { name -> WasmDebugFixtures.functions("c-dwarf5-two-units").single { it.name == name } }

        assertEquals(emptyMap(), session.resolver.wasmLocalNames("add_twice"))
        assertEquals(emptyMap(), session.resolver.wasmLocalNames("add_twice", session.codeStart + twice.middle))
        assertEquals(emptyList(), session.resolver.memoryVariablesAt(session.codeStart + twice.middle))

        val names = mapOf(0L to "left", 1L to "right", 2L to "sum")
        assertEquals(names, session.resolver.wasmLocalNames("add"))
        assertEquals(names, session.resolver.wasmLocalNames("add", session.codeStart + add.middle))
    }

    // Names by position

    @Test
    fun `no names are guessed in a function with an unread location`() {
        val resolver = Session("c-dwarf5-O2").resolver

        // No variable of _start has a readable location, one of mix has.
        assertEquals(emptyMap(), resolver.wasmLocalNames("_start"))
        assertEquals(mapOf(0L to "seed"), resolver.wasmLocalNames("mix"))
    }

    @Test
    fun `no names are guessed for a function without a range`() {
        // Every call of scale is inlined, so its DIE has parameters and locals but no code.
        assertEquals(emptyMap(), Session("c-dwarf5-O2").resolver.wasmLocalNames("scale"))
        assertEquals(emptyMap(), Session("c-dwarf5-O0").resolver.wasmLocalNames("scale"))
    }

    @Test
    fun `names of a Rust function in memory are still given by position`() {
        val resolver = Session("rust-dwarf5").resolver

        assertEquals(mapOf(0L to "left", 1L to "right"), resolver.wasmLocalNames("rust_add"))
        assertEquals(mapOf(0L to "seed", 1L to "mask", 2L to "mixed"), resolver.wasmLocalNames("rust_mix"))
    }

    @Test
    fun `unread variables are found by location and not in functions that were read`() {
        val optimized = Session("c-dwarf5-O2")
        for (function in WasmDebugFixtures.functions("c-dwarf5-O2")) {
            assertTrue(optimized.resolver.hasUnreadVariables(function.name, optimized.codeStart + function.middle), function.name)
        }
        assertEquals(emptySet(), optimized.load.missing)

        val partial = Session("broken/one-unit-unsupported")
        val add = WasmDebugFixtures.functions("c-dwarf5-two-units").single { it.name == "add" }
        assertFalse(partial.resolver.hasUnreadVariables("add", partial.codeStart + add.middle))
    }

    // Unread line tables

    @Test
    fun `without any line table variables, names and inlined calls stay`() {
        val session = Session("broken/line-table")

        assertEquals(setOf(SOURCE_POSITIONS), session.load.missing)
        assertEquals(emptySet(), session.resolver.knownSourceFiles())
        for (function in WasmDebugFixtures.functions("c-dwarf5-O0")) {
            assertNull(session.resolver.wasmOffsetToSource(session.codeStart + function.middle), function.name)
        }
        assertSameVariables(Session("c-dwarf5-O0"), session, "c-dwarf5-O0") { true }
    }

    @Test
    fun `create gives a resolver without source positions too`() {
        val resolver = assertNotNull(CdpSourceLocationResolver.create(WasmDebugFixtures.bytes("broken/line-table")))
        assertTrue(resolver.hasDwarfSubprogram("add"))
    }

    @Test
    fun `an unread line table of one unit leaves the other unit as it is`() {
        val intact = Session("c-dwarf5-two-units")
        val broken = Session("broken/one-line-table")

        assertEquals(setOf(SOURCE_POSITIONS), broken.load.missing)
        for (function in WasmDebugFixtures.functions("c-dwarf5-two-units")) {
            for (offset in function.start until function.end) {
                val expected = if (function.sourceFile == "wasm_second.c") null else intact.source(offset)
                assertEquals(expected, broken.source(offset), "${function.name} at $offset")
            }
        }
        for (stop in WasmDebugFixtures.stops("c-dwarf5-two-units").filter { it.sourceFile == "wasm_debug.c" }) {
            assertEquals(intact.offsets(stop.sourceFile, stop.line), broken.offsets(stop.sourceFile, stop.line), "$stop")
        }
        assertSameVariables(intact, broken, "c-dwarf5-two-units") { it.sourceFile == "wasm_second.c" }
    }

    @Test
    fun `a line table of the 64-bit format of DWARF 5 is reported`() {
        val module = HandMadeWasm(
            bodySizes = listOf(40),
            functions = listOf(Function("real", 2, 40, listOf(Variable("value", 0)))),
            lineTables = emptyList(),
            rawLineSection = lineTable64(),
        )
        val load = CdpSourceLocationResolver.load(module.bytes)

        assertEquals(setOf(SOURCE_POSITIONS), load.missing)
        val resolver = assertNotNull(load.resolver)
        assertNull(resolver.wasmOffsetToSource(module.codeStart + 10uL))
        assertEquals(mapOf(0L to "value"), resolver.wasmLocalNames("real"))
    }

    /** Valid DWARF 5 with one directory, one file and one sequence. */
    private fun lineTable64(): ByteArray {
        val header = HandMadeWasm.Bytes().apply {
            u1(1).u1(1).u1(1).u1(0xfb).u1(14).u1(13)
            intArrayOf(0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1).forEach { u1(it) }
            repeat(2) { u1(1).uleb(1).uleb(8).uleb(1).string(if (it == 0) "." else "hand.c") } // DW_LNCT_path as DW_FORM_string
        }
        val program = HandMadeWasm.Bytes().u1(0).u1(5).u1(2).u4(2).u1(1).u1(2).uleb(40).u1(0).u1(1).u1(1)
        return HandMadeWasm.Bytes()
            .u4(0xffffffff).u4((2 + 1 + 1 + 8 + header.size + program.size).toLong()).u4(0)
            .u1(5).u1(0).u1(4).u1(0)
            .u4(header.size.toLong()).u4(0)
            .raw(header.toByteArray()).raw(program.toByteArray()).toByteArray()
    }

    /** At every address of every function, and for every line that they are made of. */
    private fun assertSamePositions(intact: Session, broken: Session, fixture: String) {
        val lines = mutableSetOf<Pair<String, Int>>()
        for (function in WasmDebugFixtures.functions(fixture)) {
            for (offset in function.start until function.end) {
                val expected = assertNotNull(intact.source(offset))
                if (expected.second == 0) continue // Code without a line. Only the list of the units keeps such rows.
                assertEquals(expected, broken.source(offset), "${function.name} at $offset")
                lines += expected.first.substringAfterLast('/') to expected.second
            }
        }
        assertTrue(lines.size > 10)
        for ((file, line) in lines) assertEquals(intact.offsets(file, line), broken.offsets(file, line), "$file:$line")
    }

    /** [withoutLines] says whether the line table of a function was not read, so that the file of a call is not known. */
    private fun assertSameVariables(
        intact: Session,
        broken: Session,
        fixture: String,
        withoutLines: (WasmDebugFixtures.LinkedFunction) -> Boolean,
    ) {
        var calls = 0
        for (function in WasmDebugFixtures.functions(fixture)) {
            assertEquals(intact.resolver.wasmLocalNames(function.name), broken.resolver.wasmLocalNames(function.name), function.name)
            assertFalse(broken.resolver.hasUnreadVariables(function.name, broken.codeStart + function.middle), function.name)

            for (offset in function.start until function.end) {
                val address = intact.codeStart + offset
                val place = "${function.name} at $offset"
                val variables = intact.resolver.memoryVariablesAt(address)
                assertTrue(variables.isNotEmpty(), place)
                assertEquals(variables, broken.resolver.memoryVariablesAt(address), place)
                assertEquals(intact.resolver.wasmLocalNames(function.name, address), broken.resolver.wasmLocalNames(function.name, address))

                val frames = intact.resolver.inlinedFramesAt(address)
                calls += frames.size
                val expected: List<DwarfInlineFrame> = if (withoutLines(function)) frames.map { it.copy(callFile = null) } else frames
                assertEquals(expected, broken.resolver.inlinedFramesAt(address), place)
            }
        }
        assertTrue(calls > 0, "no inlined calls in $fixture")
    }

    private class Session(module: String) {
        private val bytes = WasmDebugFixtures.bytes(module)
        val codeStart = WasmDebugFixtures.codeStart(bytes)
        val load = CdpSourceLocationResolver.load(bytes)
        val resolver = assertNotNull(load.resolver, "no resolver for $module")

        /** File and line at [offset] of the code section. */
        fun source(offset: ULong): Pair<String, Int>? = resolver.wasmOffsetToSource(codeStart + offset)?.let { it.file to it.line }

        /** Offsets in the code section for the 1-based [line]. */
        fun offsets(file: String, line: Int): List<ULong> =
            resolver.sourceToAllWasmOffsets(file, line - 1).map { it - codeStart }.sorted()
    }
}
