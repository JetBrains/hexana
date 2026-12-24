package org.jetbrains.hexana.shared

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * [CdpSourceLocationResolver] on `operand-stack.wasm`, built by `wasm-tools parse --generate-dwarf lines`.
 * Its DWARF 5 line table keeps file and directory names in `.debug_str` (`DW_FORM_strp`).
 *
 * `wasm-tools` 1.245.1 gives a line the address of the last byte of the previous instruction. The
 * expected offsets below repeat what the file says; the resolver must not correct them. For example,
 * the file maps 57 to line 8, although 57 is the real start of `nop` on line 7.
 */
class CdpDebugStrNamesTest {
    private val resolver: CdpSourceLocationResolver by lazy {
        val fixture = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("debugInfo/dwarf-fixtures/test-data/wasm32/operand-stack.wasm") }
            .first { Files.exists(it) }
        assertNotNull(CdpSourceLocationResolver.create(Files.readAllBytes(fixture)), "no resolver for $fixture")
    }

    @Test
    fun `file name is read from debug_str`() {
        assertEquals(setOf("src/operand-stack.wat"), resolver.knownDwarfPaths())
    }

    @Test
    fun `breakpoint lines resolve to the offsets of the line table`() {
        // Editor lines are 0-based: 7 is source line 8.
        assertEquals(listOf(57uL), resolver.sourceToAllWasmOffsets("operand-stack.wat", 7))
        assertEquals(listOf(57uL), resolver.sourceToAllWasmOffsets("/home/user/project/src/operand-stack.wat", 7))
        assertEquals(listOf(56uL), resolver.sourceToAllWasmOffsets("operand-stack.wat", 6))
    }

    @Test
    fun `offsets resolve to the lines of the line table`() {
        val lines = listOf(56uL, 57uL, 61uL).associateWith { offset ->
            resolver.wasmOffsetToSource(offset)?.let { Triple(it.file, it.line, it.column) }
        }

        assertEquals(
            mapOf(
                56uL to Triple("src/operand-stack.wat", 7, 5),
                57uL to Triple("src/operand-stack.wat", 8, 5),
                61uL to Triple("src/operand-stack.wat", 9, 5),
            ),
            lines,
        )
    }
}
