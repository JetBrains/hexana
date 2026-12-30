package org.jetbrains.hexana.dwarf

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.streams.toList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Modules, dumps, `expected.tsv`, `run-values.tsv` and the README belong together. Uses no DWARF reader of Hexana. */
class DwarfFixtureFilesTest {
    private val fixtures = listOf(
        "c-dwarf5-O0", "c-dwarf5-O2", "c-dwarf4-O0", "c-dwarf5-two-units", "c-dwarf5-header", "cpp-dwarf4-variadic", "rust-dwarf5",
    )
    private val removedAtZero = "broken/removed-at-zero"

    @Test
    fun `every dump was made from the module next to it`() {
        for (module in fixtures + removedAtZero) {
            val hash = MessageDigest.getInstance("SHA-256").digest(WasmDwarfFixtures.bytes(module))
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

            assertEquals("# sha256 $hash", dumpLines(module).first(), module)
        }
    }

    @Test
    fun `the expected facts are those of the dumps`() {
        assertEquals(fixtures.toSet(), WasmDwarfFixtures.expected().map { it.fixture }.toSet())
        for (fixture in fixtures) assertEquals(dump(fixture).facts().sorted(), factsOf(fixture), fixture)
        assertEquals(dump(removedAtZero).facts().sorted(), factsOf("c-dwarf5-O0"), removedAtZero)
    }

    @Test
    fun `the README table agrees with the dumps`() {
        val stops = readmeStops()
        assertEquals(setOf("c-dwarf5-O0", "c-dwarf5-O2", "c-dwarf5-two-units", "c-dwarf5-header"), stops.map { it.module }.toSet())
        for (stop in stops) {
            val dump = dump(stop.module)
            val function = dump.functions.single { it.name == stop.function }
            val ofLine = dump.rows.filter { it.address in function.start until function.end && !it.endOfSequence }
                .filter { it.line == stop.line && it.file == stop.file }
            assertEquals(stop.offset.toLong(), ofLine.minOfOrNull { it.address }, "$stop")

            val texts = dump.variablesOf(stop.function).mapValues { (_, location) ->
                when (location) {
                    "unread" -> "not read"
                    "none" -> "no location"
                    else -> "a value"
                }
            }
            val shown = stop.variables.mapValues { (_, text) -> if (text == "not read" || text == "no location") text else "a value" }
            assertEquals(texts, shown, "$stop")
        }
        // One stop in every function of the modules without optimization and with it.
        for (module in listOf("c-dwarf5-O0", "c-dwarf5-O2")) {
            val functions = dump(module).functions.filter { !it.removed }.map { it.name }
            assertEquals(functions, stops.filter { it.module == module }.map { it.function })
        }
    }

    @Test
    fun `the values in the README table are those checked in Node`() {
        val shown = readmeStops().flatMap { stop ->
            stop.variables.filterValues { it != "not read" && it != "no location" }
                .map { (name, value) -> RunValue(stop.module, stop.function, stop.line, stop.offset, name, value.removePrefix("= ")) }
        }

        assertTrue(shown.isNotEmpty())
        assertEquals(WasmDwarfFixtures.runValues().sortedBy { "$it" }, shown.sortedBy { "$it" })
    }

    @Test
    fun `the removed function stands first and covers add from both placeholders`() {
        for (module in listOf("c-dwarf5-O0", "c-dwarf5-O2", "c-dwarf4-O0", "c-dwarf5-two-units", removedAtZero)) {
            val functions = dump(module).functions
            val removed = functions.single { it.removed }
            val add = functions.single { it.name == "add" }

            assertEquals(listOf("removed_by_linker", "add"), functions.take(2).map { it.name }, module)
            // From 0xFFFFFFFF as a 32-bit number the range ends one byte earlier than from 0.
            assertTrue(removed.end - 1 >= add.end, "$module: size ${removed.end} against the end of add ${add.end}")
        }
    }

    /**
     * `llvm-dwarfdump` leaves out line rows at 0xFFFFFFFF. They are shown for the variant with 0, and that one differs from
     * the intact module only in the two places that hold the placeholder.
     */
    @Test
    fun `the line rows of the removed function start at the placeholder`() {
        val dump = dump(removedAtZero)
        val sequence = dump.rows.takeWhile { !it.endOfSequence }
        assertEquals(0, sequence.first().address)
        assertEquals((13..17).toSet(), sequence.map { it.line }.toSet())
        assertTrue(sequence.last().address >= dump.functions.single { it.name == "add" }.end)

        val intact = WasmDwarfFixtures.bytes("c-dwarf5-O0")
        val changed = WasmDwarfFixtures.bytes(removedAtZero)
        val differences = intact.indices.filter { intact[it] != changed[it] }
        assertEquals(intact.size, changed.size)
        assertEquals(8, differences.size)
        assertEquals(List(8) { 0xff }, differences.map { intact[it].toInt() and 0xff })
        assertEquals(List(8) { 0 }, differences.map { changed[it].toInt() })
        assertEquals(differences[0] + 3, differences[3])
        assertEquals(differences[4] + 3, differences[7])
    }

    @Test
    fun `mix has a local and a location list in the optimized build`() {
        val locations = dump("c-dwarf5-O2").variablesOf("mix")

        assertEquals("local0", locations["seed"])
        assertEquals("unread", locations["total"])
    }

    @Test
    fun `no local path in any fixture file`() {
        val folders = listOf("Users", "home", "private").map { "/$it/" }
        // Two older modules contain the folder they were built in.
        val older = setOf("dwarf-memvars.wasm", "dwarf-types.wasm")
        val files = Files.walk(WasmDwarfFixtures.fixturesDir).use { all -> all.filter { it.isRegularFile() && it.name !in older }.toList() }
        assertTrue(files.any { it.name == "rust-dwarf5.wasm" })

        val found = files.flatMap { file ->
            val text = String(Files.readAllBytes(file), Charsets.ISO_8859_1)
            folders.filter { it in text }.map { "${file.name}: $it" }
        }

        assertEquals(emptyList(), found)
    }

    private data class Stop(
        val module: String,
        val function: String,
        val file: String,
        val line: Int,
        val offset: Int,
        val variables: Map<String, String>,
    )

    /** Rows like: | `module` | `function` | `file` | line | offset | `left` = 2, `sum` not read | */
    private fun readmeStops(): List<Stop> = Files.readAllLines(WasmDwarfFixtures.fixturesDir.resolve("README.md"))
        .filter { it.startsWith("| `c-dwarf5-") }
        .map { line -> line.trim('|', ' ').split('|').map { it.trim() } }
        .filter { it.size == 6 }
        .map { cells ->
            val variables = cells[5].split(", ").associate { text ->
                val (name, value) = assertNotNull(Regex("`(\\w+)` (.+)").matchEntire(text), text).destructured
                name to value
            }
            val (module, function, file) = cells.take(3).map { it.trim('`') }
            Stop(module, function, file, cells[3].toInt(), cells[4].trim('`').removePrefix("0x").toInt(16), variables)
        }

    private fun factsOf(fixture: String) = WasmDwarfFixtures.expected(fixture)
        .map { listOf(it.kind, it.function, it.name, it.value).joinToString("\t") }.sorted()

    private fun dump(module: String) = DwarfDumpText(dumpLines(module))

    private fun dumpLines(module: String): List<String> = Files.readAllLines(dumpFile(module))

    private fun dumpFile(module: String): Path = WasmDwarfFixtures.wasmDir.resolve("$module.dwarfdump.txt")
}
