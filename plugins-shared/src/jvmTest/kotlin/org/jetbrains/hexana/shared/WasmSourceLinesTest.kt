package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.shared.SourceFileMatch.DIFFERENT
import org.jetbrains.hexana.shared.SourceFileMatch.SAME
import org.jetbrains.hexana.shared.SourceFileMatch.UNCERTAIN
import org.jetbrains.hexana.shared.WasmLineLookup.Found
import org.jetbrains.hexana.shared.WasmLineLookup.NotFound
import org.jetbrains.hexana.shared.WasmLineLookup.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * [WasmSourceLines] on modules of the fixture folder. `wasm-tools` counts DWARF addresses from the byte after the function
 * count, the compilers from the count itself. The expected offsets come from `wasm-tools print --print-offsets`.
 */
class WasmSourceLinesTest {

    @Test
    fun shiftOfOneByte() {
        val operandStack = lines("operand-stack.wasm")
        assertEquals(Found(listOf(57)), operandStack.find(7) { SAME })
        val reproLoop = lines("repro-loop.wasm")
        assertEquals(Found(listOf(0x38)), reproLoop.find(4) { SAME })
        assertEquals(Found(listOf(0x3d)), reproLoop.find(7) { SAME })
        assertEquals(Found(listOf(0x63)), reproLoop.find(23) { SAME })
    }

    /** 130 functions: the function count takes two bytes. */
    @Test
    fun shiftOfTwoBytes() {
        val lines = lines("many-functions.wasm")
        val nops = List(130) { 3 * it + 3 }
        assertEquals(
            nops.associateWith { Found(listOf(0x9c + 4 * (it / 3 - 1))) },
            nops.associateWith { line -> lines.find(line) { SAME } },
        )
    }

    @Test
    fun specificationBase() {
        val lines = lines("dwarf-memvars.wasm")
        assertEquals(
            mapOf(10 to Found(listOf(0x130)), 11 to Found(listOf(0x145)), 12 to Found(listOf(0x16e)), 13 to Found(listOf(0x1f7))),
            (10..13).associateWith { line -> lines.find(line, match = ::isMemvars) },
        )
    }

    /** The row of the function points to its locals declaration at 0x113. The program can stop at the first instruction. */
    @Test
    fun localsDeclaration() {
        assertEquals(Found(listOf(0x116)), lines("dwarf-memvars.wasm").find(9, match = ::isMemvars))
    }

    @Test
    fun unknownShift_isUncertain() {
        val shifted = bytes("repro-loop.wasm")
            .patch(setAddress(TICK), setAddress(TICK + 2))
            .patch(setAddress(SPIN), setAddress(SPIN + 2))
            .patch(setAddress(START), setAddress(START + 2))
        for (line in listOf(4, 7, 9, 23)) assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), shifted.find(line), "line $line")
        assertNull(lines(shifted).positionAt(0x3d))
    }

    /** One byte more is what a compiler would write for `$tick`. The other functions still count from the byte after the count. */
    @Test
    fun differentBasesInOneUnit_areUncertain() {
        val mixed = bytes("repro-loop.wasm").patch(setAddress(TICK), setAddress(TICK + 1))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), mixed.find(7))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), mixed.find(23))
    }

    /** Linkers leave the lines of a removed function at 0 or at a tombstone. The rest of the module is not affected. */
    @Test
    fun deadCode_isSkipped() {
        for (address in listOf(0, -1, -2)) {
            val module = bytes("repro-loop.wasm").patch(setAddress(TICK), setAddress(address))
            assertEquals(NotFound(Reason.NO_CODE_ON_LINE), module.find(7), "tick at $address")
            assertEquals(Found(listOf(0x63)), module.find(23), "tick at $address")
        }
    }

    /** Line 6 at the operand of `local.get`, everything else as before. */
    @Test
    fun addressInsideInstruction_isUncertain() {
        val module = bytes("repro-loop.wasm").patch(byteArrayOf(0x23, 0x21, 0x2f, 0x2f), byteArrayOf(0x23, 0x21, 0x21, 0x3d))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), module.find(6))
        assertEquals(Found(listOf(0x3d)), module.find(7))
    }

    /** Counted from the function count, line 5 would be the `nop` of line 4: an instruction start, but the wrong one. */
    @Test
    fun instructionStartIsNoProof() {
        assertEquals(Found(listOf(58)), lines("operand-stack.wasm").find(8) { SAME })
        val endMovedByTwo = bytes("repro-loop.wasm")
            .patch(TICK_ROWS + byteArrayOf(0x02, 0x01, 0x00, 0x01, 0x01), TICK_ROWS + byteArrayOf(0x02, 0x03, 0x00, 0x01, 0x01))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), endMovedByTwo.find(5))
    }

    /**
     * `$tick` as a compiler would write it, counted from the function count, with a `DW_LNS_fixed_advance_pc` of one byte between
     * line 4 (0x38) and line 5 (0x39). The resolver ignores that opcode. Then only the other base fits the end of the sequence, and
     * line 4 would be at 0x39, which is an instruction start too.
     */
    @Test
    fun ignoredAdvance_isUncertain() {
        val rows = byteArrayOf(0x23, 0x09, 0x01, 0x00, 0x13, 0x02, 0x06, 0x00, 0x01, 0x01)
        val advanced = bytes("repro-loop.wasm").patch(TICK_ROWS + byteArrayOf(0x02, 0x01, 0x00, 0x01, 0x01), rows)

        val module = advanced.patch(setAddress(TICK), setAddress(TICK + 1))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), module.find(4))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), module.find(5))
        assertNull(lines(module).positionAt(0x39))
        assertEquals(Found(listOf(0x63)), module.find(23), "a sequence without the opcode is not affected")

        val removed = advanced.patch(setAddress(TICK), setAddress(0))
        assertEquals(NotFound(Reason.UNCERTAIN_ADDRESS), removed.find(4), "also if the sequence looks like removed code")
    }

    @Test
    fun reasons() {
        val module = bytes("repro-loop.wasm")
        assertEquals(NotFound(Reason.NO_CODE_ON_LINE), module.find(2))
        assertEquals(NotFound(Reason.NO_CODE_ON_LINE), module.find(1000))
        assertEquals(NotFound(Reason.FILE_UNKNOWN), lines(module).find(7) { DIFFERENT })
        assertEquals(NotFound(Reason.UNCERTAIN_FILE), lines(module).find(7) { UNCERTAIN })

        assertEquals(NotFound(Reason.NO_DEBUG_INFO), SyntheticWasmModules.noTags.find(7))
        val component = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00)
        assertEquals(NotFound(Reason.COMPONENT), component.find(7))

        // An extended opcode without room for the opcode itself.
        val broken = module.patch(setAddress(TICK), byteArrayOf(0x00, 0x00, 0x02, TICK.toByte(), 0x00, 0x00, 0x00))
        assertEquals(NotFound(Reason.UNREADABLE), broken.find(7))
        assertNull(lines(broken).positionAt(0x3d))
    }

    @Test
    fun cancelledSearch_hasNoResult() {
        assertNull(lines("repro-loop.wasm").find(7, isCancelled = { true }) { SAME })
    }

    /** All 130 functions are in one unit of the line table. In a large module such a unit takes seconds. */
    @Test
    fun searchIsCancelledInsideAUnit() {
        val lines = lines("many-functions.wasm")
        fun assertCancelled(checksBefore: Int, message: String) {
            var checks = 0
            assertNull(lines.find(3, isCancelled = { ++checks > checksBefore }) { SAME }, message)
            assertEquals(true, checks <= checksBefore + 3, "$message: $checks checks, so the search went on")
        }
        assertCancelled(10, "while the unit is read for the first time")
        assertCancelled(200, "later in the unit")
        assertEquals(Found(listOf(0x9c)), lines.find(3) { SAME }, "a cancelled search leaves nothing half read")
        assertCancelled(10, "while the known unit is searched for the line")
    }

    /** The module names the user's file and files of Rust's own libraries. */
    @Test
    fun fileChoice() {
        val lines = lines("dwarf-memvars.wasm")
        val paths = HashSet<String>()
        assertEquals(Found(listOf(0x130)), lines.find(10) { path -> isMemvars(path).also { paths += path } })
        assertEquals(true, MEMVARS in paths && paths.size > 1, "$paths")
        assertFalse(paths.any { it.isBlank() })

        assertEquals(NotFound(Reason.FILE_UNKNOWN), lines.find(10) { DIFFERENT })
        assertEquals(NotFound(Reason.UNCERTAIN_FILE), lines.find(10) { if (it == MEMVARS) UNCERTAIN else DIFFERENT })
        assertEquals(
            Found(listOf(0x130)),
            lines.find(10) { if (it == MEMVARS) SAME else UNCERTAIN },
            "a certain match counts, another one that is not certain does not matter",
        )

        // Two paths of the module stand for two spellings of one file. Each has code on lines where the other has none.
        assertEquals(true, STD_ALLOC in paths, "$paths")
        val twoPaths = { path: String -> if (path == MEMVARS || path == STD_ALLOC) SAME else DIFFERENT }
        for (line in listOf(10, 461, 100)) {
            assertEquals(
                NotFound(Reason.UNCERTAIN_FILE),
                lines.find(line, existingFile = { null }, match = twoPaths),
                "line $line: neither path exists here, so only their tails match, and they can be two files",
            )
        }
        assertEquals(
            mapOf(10 to Found(listOf(0x130)), 461 to Found(listOf(0x269)), 100 to NotFound(Reason.NO_CODE_ON_LINE)),
            listOf(10, 461, 100).associateWith { lines.find(it, existingFile = { "/project/lib.rs" }, match = twoPaths) },
            "both paths are the same file on this machine",
        )
    }

    @Test
    fun positionAt() {
        val lines = lines("repro-loop.wasm")
        fun lineAt(offset: Int): Int? = lines.positionAt(offset)?.also { assertEquals("src/repro-loop.wat", it.path) }?.line

        assertEquals(4, lineAt(0x38))
        assertEquals(7, lineAt(0x3d))
        assertEquals(6, lineAt(0x3c), "inside an instruction")
        assertEquals(23, lineAt(0x65 - 1), "the return address of the call on line 23, minus one")
        assertEquals(24, lineAt(0x65))

        assertNull(lineAt(0x37), "the locals declaration before the first row")
        assertNull(lineAt(0x3f), "the size field of the next function")
        assertNull(lineAt(0x10), "the type section")
        assertNull(lineAt(0x6b), "after the code")
        assertNull(lineAt(-1))
        assertNull(lineAt(Int.MAX_VALUE))

        assertEquals(WasmSourcePosition(MEMVARS, 11), lines("dwarf-memvars.wasm").positionAt(0x145))
        assertNull(lines(SyntheticWasmModules.noTags).positionAt(0x10))
    }

    /**
     * Files are counted from 0 in DWARF 5, but a sequence that does not set the file is in file 1. The rows of `wasm_header.h`
     * and of `wasm_debug.rs` do not set it. The lines are read from the text of `llvm-dwarfdump`.
     */
    @Test
    fun dwarf5Lines() {
        val expected = mapOf(
            Line("c-dwarf5-header", "wasm_header.h", 4) to listOf(0x99),
            Line("c-dwarf5-header", "wasm_header.h", 7) to listOf(0xcf),
            Line("c-dwarf5-header", "wasm_header.c", 7) to listOf(0x20),
            Line("c-dwarf5-header", "wasm_header.c", 8) to listOf(0x3b),
            Line("rust-dwarf5", "wasm_debug.rs", 13) to listOf(0x1e),
            Line("rust-dwarf5", "wasm_debug.rs", 21) to listOf(0x68),
            Line("c-dwarf5-O0", "wasm_debug.c", 21) to listOf(0x42),
            Line("c-dwarf5-O0", "wasm_debug.c", 8) to listOf(0x177), // inlined into one function
            Line("c-dwarf5-O2", "wasm_debug.c", 28) to listOf(0x54),
            Line("c-dwarf5-two-units", "wasm_debug.c", 51) to listOf(0x2cc),
            Line("c-dwarf5-two-units", "wasm_second.c", 6) to listOf(0x396, 0x436), // inlined into two functions
            Line("c-dwarf5-two-units", "wasm_second.c", 17) to listOf(0x468),
        )
        assertEquals(
            expected.mapValues { (line, offsets) -> Found(offsets.map { it + codeStart(line.module) }) },
            expected.mapValues { (line, _) -> lines("${line.module}.wasm").find(line.number, match = named(line.file)) },
        )
        for ((line, offsets) in expected) for (offset in offsets) {
            val position = lines("${line.module}.wasm").positionAt(offset + codeStart(line.module))
            assertEquals(line.file to line.number, position?.let { it.path.substringAfterLast('/') to it.line }, "$line at $offset")
        }
    }

    /** `add` in DWARF 4 and 5, and a function that the linker removed: its lines stay at 0xffffffff, with older linkers at 0. */
    @Test
    fun dwarf5RemovedFunction() {
        for (module in listOf("c-dwarf4-O0", "c-dwarf5-O0", "broken/removed-at-zero")) {
            val lines = lines("$module.wasm")
            assertEquals(NotFound(Reason.NO_CODE_ON_LINE), lines.find(14, match = named("wasm_debug.c")), module)
            assertEquals(Found(listOf(0x42 + codeStart(module))), lines.find(21, match = named("wasm_debug.c")), module)
        }
    }

    /** Whoever cannot read a line table does not know that it lacks a file or a line. */
    @Test
    fun unreadLineTable() {
        val lines = lines("broken/one-line-table.wasm")
        assertEquals(Found(listOf(0x42 + codeStart("broken/one-line-table"))), lines.find(21, match = named("wasm_debug.c")))
        assertEquals(NotFound(Reason.UNREADABLE), lines.find(17, match = named("wasm_second.c")), "a file of the unread table")
        assertEquals(NotFound(Reason.UNREADABLE), lines.find(12, match = named("wasm_debug.c")), "a line without code in the other")
        assertEquals(NotFound(Reason.UNREADABLE), lines("broken/line-table.wasm").find(21, match = named("wasm_debug.c")))
    }

    /** The line table does not need the other sections, in which LLDB finds a form that it does not know. */
    @Test
    fun unreadableUnit_hasLines() {
        for (module in listOf("broken/unsupported-form", "broken/one-unit-unsupported", "broken/scan-stopped", "broken/unknown-tag")) {
            assertEquals(Found(listOf(0x42 + codeStart(module))), lines("$module.wasm").find(21, match = named("wasm_debug.c")), module)
        }
    }

    @Test
    fun fixturesHoldNoPersonalPath() {
        for (name in listOf("repro-loop", "many-functions")) {
            val module = bytes("$name.wasm")
            val paths = HashSet<String>()
            lines(module).find(3) { paths += it; SAME }
            assertEquals(setOf("src/$name.wat"), paths)
            val text = module.toString(Charsets.ISO_8859_1)
            assertEquals(1, text.split("src\u0000$name.wat\u0000").size - 1, "the names in .debug_str of $name")
            assertFalse(listOf("/Users/", "/home/", "/private/", "/tmp/").any { it in text }, name)
        }
    }

    private fun isMemvars(path: String) = if (path == MEMVARS) SAME else DIFFERENT

    private data class Line(val module: String, val file: String, val number: Int)

    private fun named(file: String) = { path: String -> if (path.substringAfterLast('/') == file) SAME else DIFFERENT }

    /** The addresses in the text of `llvm-dwarfdump` count from here. */
    private fun codeStart(module: String): Int = WasmDebugFixtures.codeStart(WasmDebugFixtures.bytes(module)).toInt()

    private fun ByteArray.find(line: Int): WasmLineLookup? = lines(this).find(line) { SAME }

    private fun lines(fixture: String) = lines(bytes(fixture))

    private fun lines(module: ByteArray) = WasmSourceLines.create(module.toCommonByteBuffer())

    private fun bytes(fixture: String): ByteArray = WasmDebugFixtures.bytes(fixture.removeSuffix(".wasm"))

    /** Replaces the only occurrence of [old]. */
    private fun ByteArray.patch(old: ByteArray, new: ByteArray): ByteArray {
        assertEquals(old.size, new.size)
        val at = (0..size - old.size).filter { start -> old.indices.all { this[start + it] == old[it] } }.also {
            assertEquals(1, it.size, "occurrences of ${old.toList()}")
        }.single()
        return copyOf().also { new.copyInto(it, at) }
    }

    /** `DW_LNE_set_address` with 32 bits. */
    private fun setAddress(address: Int): ByteArray = byteArrayOf(0x00, 0x05, 0x02) + ByteArray(4) { (address shr (8 * it)).toByte() }

    private companion object {
        /** DWARF 4: the folder is only in `.debug_info`. The files of Rust's libraries have theirs, as in `library/std/src/lib.rs`. */
        const val MEMVARS = "lib.rs"

        /** Another file of the same module. Line 461 is `__rdl_alloc`, whose first instruction is at 0x269. */
        const val STD_ALLOC = "library/std/src/alloc.rs"

        /** Where the sequences of the three functions of repro-loop.wasm start in the line table. */
        const val TICK = 0x01
        const val SPIN = 0x0a
        const val START = 0x23

        /** The special opcodes for the lines 4 to 7 of `$tick`, up to its `end`. */
        val TICK_ROWS = byteArrayOf(0x23, 0x21, 0x2f, 0x2f, 0x20)
    }
}
