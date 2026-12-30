package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** Function names of a module that clang built with DWARF 5, see `debugInfo/dwarf-fixtures/README.md`. */
class WasmDwarfNameIndexTest {
    private val wasmDir: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .map { it.resolve("debugInfo/dwarf-fixtures/test-data/wasm32") }
        .first { Files.isDirectory(it) }

    @Test
    fun `functions have their names of DWARF 5`() {
        // The code section has them in the order of their addresses, and the module imports nothing.
        val expected = Files.readAllLines(wasmDir.resolve("expected.tsv")).map { it.split('\t') }
            .filter { it[0] == "c-dwarf5-O0" && it[1] == "function" && it[4] != "removed" }
            .sortedBy { it[4].substringBefore('-').removePrefix("0x").toInt(16) }.map { it[2] }
        val provider = WasmBinaryProvider(Files.readAllBytes(wasmDir.resolve("c-dwarf5-O0.wasm")).toCommonByteBuffer())
        assertEquals(expected.size, provider.functionIndexSpaceSize)

        val index = WasmDwarfNameIndex(provider)
        assertEquals(expected, List(expected.size) { index.nameFor(it) })
    }
}