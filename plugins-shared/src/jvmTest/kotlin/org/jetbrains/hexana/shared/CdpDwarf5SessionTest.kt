package org.jetbrains.hexana.shared

import org.jetbrains.hexana.dwarf.DwarfTypeInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a Node.js or browser session shows for modules that clang built with DWARF 5, compared with `expected.tsv`. */
class CdpDwarf5SessionTest {

    @Test
    fun `positions of the build without optimization`() = assertPositions("c-dwarf5-O0")

    @Test
    fun `positions of the optimized build`() = assertPositions("c-dwarf5-O2")

    @Test
    fun `positions of two units`() = assertPositions("c-dwarf5-two-units")

    @Test
    fun `positions of code from a header`() = assertPositions("c-dwarf5-header")

    /** Lines and offsets are those of `rust-dwarf5.dwarfdump.txt`. */
    @Test
    fun `positions of the Rust module`() {
        val session = Session("rust-dwarf5")
        for ((line, offset) in listOf(13 to 0x1euL, 20 to 0x55uL, 21 to 0x68uL)) {
            val shown = assertNotNull(session.resolver.wasmOffsetToSource(session.codeStart + offset))
            assertEquals("wasm_debug.rs" to line, shown.file.substringAfterLast('/') to shown.line)
            assertEquals(listOf(session.codeStart + offset), session.resolver.sourceToAllWasmOffsets("wasm_debug.rs", line - 1))
        }
    }

    @Test
    fun `variables in memory of the build without optimization`() = assertMemoryVariables("c-dwarf5-O0")

    @Test
    fun `variables in memory of two units`() = assertMemoryVariables("c-dwarf5-two-units")

    @Test
    fun `types have names and signed enum values`() {
        val session = Session("c-dwarf5-O0")
        val classify = WasmDebugFixtures.functions("c-dwarf5-O0").single { it.name == "classify" }
        val types = session.resolver.memoryVariablesAt(session.codeStart + classify.middle).associate { it.name to it.type }

        assertEquals("int", assertIs<DwarfTypeInfo.Base>(types["amount"]).name)
        val level = assertIs<DwarfTypeInfo.Enumeration>(types["level"])
        assertEquals("Level", level.name)
        val expected = WasmDebugFixtures.facts("c-dwarf5-O0").filter { it.kind == "enum-value" }.map { it.name to it.value.toLong() }
        assertEquals(expected, level.enumerators.map { it.name to it.value })
    }

    @Test
    fun `names of Wasm locals of the optimized build`() {
        val resolver = Session("c-dwarf5-O2").resolver
        val variables = WasmDebugFixtures.facts("c-dwarf5-O2").filter { it.kind == "variable" }

        for (function in WasmDebugFixtures.functions("c-dwarf5-O2")) {
            val expected = variables.filter { it.function == function.name && it.value.startsWith("local") }
                .associate { it.value.removePrefix("local").toLong() to it.name }
            assertEquals(expected, resolver.wasmLocalNames(function.name), function.name)
        }
    }

    @Test
    fun `inlined calls of one unit and of two units`() {
        for (fixture in listOf("c-dwarf5-O0", "c-dwarf5-two-units")) {
            val session = Session(fixture)
            val expected = WasmDebugFixtures.facts(fixture).filter { it.kind == "inlined-call" }
                .map { "${it.function}: ${it.name} called in line ${it.value}" }

            val found = WasmDebugFixtures.functions(fixture).flatMap { function ->
                (function.start until function.end).flatMap { session.resolver.inlinedFramesAt(session.codeStart + it) }
                    .map { "${function.name}: ${it.name} called in line ${it.callLine}" }.distinct()
            }
            assertTrue(expected.isNotEmpty())
            assertEquals(expected, found, fixture)
        }
    }

    /** Both directions, for every breakpoint line of the README. A line that is compiled into two functions has two offsets. */
    private fun assertPositions(fixture: String) {
        val session = Session(fixture)
        val stops = WasmDebugFixtures.stops(fixture)
        assertTrue(stops.isNotEmpty())

        for (stop in stops) {
            val shown = assertNotNull(session.resolver.wasmOffsetToSource(session.codeStart + stop.offset), "$stop")
            assertEquals(stop.sourceFile to stop.line, shown.file.substringAfterLast('/') to shown.line, "$stop")

            val sameLine = stops.filter { it.sourceFile == stop.sourceFile && it.line == stop.line }.map { it.offset }.sorted()
            val offsets = session.resolver.sourceToAllWasmOffsets(stop.sourceFile, stop.line - 1).map { it - session.codeStart }
            assertEquals(sameLine, offsets.sorted(), "$stop")
        }
    }

    private fun assertMemoryVariables(fixture: String) {
        val session = Session(fixture)
        val facts = WasmDebugFixtures.facts(fixture)

        for (function in WasmDebugFixtures.functions(fixture)) {
            val expected = facts.memoryVariablesOf(function.name)
            assertTrue(expected.isNotEmpty(), function.name)
            for (offset in listOf(function.start, function.middle)) {
                assertEquals(expected, session.resolver.memoryVariablesAt(session.codeStart + offset).asFacts(), "${function.name} $offset")
            }
        }
    }

    private class Session(fixture: String) {
        private val bytes = WasmDebugFixtures.bytes(fixture)
        val codeStart = WasmDebugFixtures.codeStart(bytes)
        val resolver = assertNotNull(CdpSourceLocationResolver.create(bytes), "no resolver for $fixture")
    }
}
