package org.jetbrains.hexana.shared

import java.nio.file.Files
import java.nio.file.Path

/** The modules of `debugInfo/dwarf-fixtures/test-data/wasm32` and the facts written down for them, see the README there. */
internal object WasmDebugFixtures {
    private val wasmDir: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .map { it.resolve("debugInfo/dwarf-fixtures/test-data/wasm32") }
        .first { Files.isDirectory(it) }

    fun bytes(module: String): ByteArray = Files.readAllBytes(wasmDir.resolve("$module.wasm"))

    fun facts(fixture: String): List<Fact> = rows("expected.tsv").filter { it[0] == fixture }
        .map { Fact(kind = it[1], function = it[2], name = it[3], value = it[4]) }

    /** Functions with code in the module. */
    fun functions(fixture: String): List<LinkedFunction> = facts(fixture).filter { it.kind == "function" && it.value != "removed" }
        .map { fact ->
            val (start, end) = fact.value.substringBefore(' ').split('-').map { it.removePrefix("0x").toULong(16) }
            LinkedFunction(fact.function, start, end, sourceFileOf(fixture, fact.function))
        }

    /** The breakpoint lines of the README. */
    fun stops(fixture: String): List<Stop> = rows("run-values.tsv").filter { it[0] == fixture }
        .map { Stop(it[1], line = it[2].toInt(), offset = it[3].removePrefix("0x").toULong(16), sourceFileOf(fixture, it[1])) }.distinct()

    /** The line at each address of the code section, by the rows in the text of `llvm-dwarfdump`. Line 0 means "no line" and is left out. */
    fun lineInDump(fixture: String): (ULong) -> Int {
        val row = Regex("""^0x([0-9a-f]{16})\s+(\d+)\s+\d+\s+\d+\s.*""")
        val rows = Files.readAllLines(wasmDir.resolve("$fixture.dwarfdump.txt")).filter { "end_sequence" !in it }
            .mapNotNull { row.matchEntire(it) }.map { it.groupValues[1].toULong(16) to it.groupValues[2].toInt() }
            .filter { it.second > 0 }.sortedBy { it.first }
        return { offset -> rows.last { it.first <= offset }.second }
    }

    /** Where the content of the code section starts. Offsets of the debug info count from there. */
    fun codeStart(module: ByteArray): ULong {
        var position = 8
        while (true) {
            val id = module[position++].toInt()
            var size = 0
            var shift = 0
            do {
                val byte = module[position++].toInt()
                size = size or ((byte and 0x7f) shl shift)
                shift += 7
            } while (byte and 0x80 != 0)
            if (id == 10) return position.toULong()
            position += size
        }
    }

    private fun rows(file: String): List<List<String>> = Files.readAllLines(wasmDir.resolve(file))
        .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }

    /** One row of `expected.tsv`. */
    data class Fact(val kind: String, val function: String, val name: String, val value: String)

    /** [start] and [end] count from the content of the code section. */
    data class LinkedFunction(val name: String, val start: ULong, val end: ULong, val sourceFile: String) {
        val middle: ULong get() = (start + end) / 2uL
    }

    data class Stop(val function: String, val line: Int, val offset: ULong, val sourceFile: String)

    private fun sourceFileOf(fixture: String, function: String) = when {
        function in listOf("add_twice", "add_thrice") -> "wasm_second.c"
        function == "clamp" -> "wasm_header.h"
        fixture == "c-dwarf5-header" -> "wasm_header.c"
        else -> "wasm_debug.c"
    }
}

/** The variables of [function] that live in linear memory, as `name fbreg+offset`, sorted. */
internal fun List<WasmDebugFixtures.Fact>.memoryVariablesOf(function: String): List<String> =
    filter { it.kind == "variable" && it.function == function && it.value.startsWith("fbreg") }.map { "${it.name} ${it.value}" }.sorted()

internal fun List<CdpMemoryVariable>.asFacts(): List<String> = map { "${it.name} fbreg+${it.fbregOffset}" }.sorted()
