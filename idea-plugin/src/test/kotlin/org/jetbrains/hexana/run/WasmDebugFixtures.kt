package org.jetbrains.hexana.run

import java.io.File

/** The modules of `debugInfo/dwarf-fixtures/test-data/wasm32` and the facts written down for them, see the README there. */
internal object WasmDebugFixtures {
    val directory: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "debugInfo/dwarf-fixtures/test-data/wasm32") }
        .first { it.isDirectory }
        .canonicalFile

    fun file(module: String): File = File(directory, "$module.wasm")

    fun bytes(module: String): ByteArray = file(module).readBytes()

    fun facts(fixture: String): List<Fact> = rows("expected.tsv").filter { it[0] == fixture }
        .map { Fact(kind = it[1], function = it[2], name = it[3], value = it[4]) }

    /** Functions with code in the module. */
    fun functions(fixture: String): List<LinkedFunction> = facts(fixture).filter { it.kind == "function" && it.value != "removed" }
        .map { fact ->
            val (range, frameBase) = fact.value.split(' ')
            val (start, end) = range.split('-').map { it.removePrefix("0x").toULong(16) }
            LinkedFunction(fact.function, start, end, frameBase)
        }

    fun runValues(fixture: String): List<RunValue> = rows("run-values.tsv").filter { it[0] == fixture }
        .map { RunValue(it[1], it[2].toInt(), it[3].removePrefix("0x").toInt(16), it[4], it[5]) }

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

    private fun rows(name: String): List<List<String>> = File(directory, name).readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }

    /** One row of `expected.tsv`. */
    data class Fact(val kind: String, val function: String, val name: String, val value: String)

    /** [start] and [end] count from the content of the code section. */
    data class LinkedFunction(val name: String, val start: ULong, val end: ULong, val frameBase: String) {
        val middle: ULong get() = (start + end) / 2uL
    }

    /** One row of `run-values.tsv`; [offset] counts from the content of the code section. */
    data class RunValue(val function: String, val line: Int, val offset: Int, val variable: String, val value: String)
}
