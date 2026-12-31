package org.jetbrains.hexana.shared

import org.jetbrains.hexana.dwarf.DwarfLineUnitHeader
import org.jetbrains.hexana.dwarf.DwarfSourceLocationResolver
import org.jetbrains.hexana.dwarf.LineRow
import org.jetbrains.hexana.dwarf.LineSequenceStart
import org.jetbrains.hexana.dwarf.readDwarfOrNull
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.shared.WasmLineLookup.Found
import org.jetbrains.hexana.shared.WasmLineLookup.NotFound
import org.jetbrains.hexana.shared.WasmLineLookup.Reason
import org.jetbrains.hexana.wasm.ComponentModule
import org.jetbrains.hexana.wasm.WasmModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor
import org.jetbrains.hexana.wasm.sections.codeEntryOpcodesStart

/** Is the file with a DWARF path the file of a breakpoint? */
enum class SourceFileMatch { SAME, DIFFERENT, UNCERTAIN }

/** A source [line] (1-based) in the file with the DWARF path [path]. */
data class WasmSourcePosition(val path: String, val line: Int)

/** Result of [WasmSourceLines.find]. */
sealed interface WasmLineLookup {
    /** Module-absolute [offsets] of the instructions to stop at: sorted, distinct, each the start of an instruction. */
    data class Found(val offsets: List<Int>) : WasmLineLookup

    /** No address can be given for the line, because of [reason]. */
    data class NotFound(val reason: Reason) : WasmLineLookup

    /** Why a line has no address. */
    enum class Reason { NO_DEBUG_INFO, UNREADABLE, FILE_UNKNOWN, UNCERTAIN_FILE, NO_CODE_ON_LINE, UNCERTAIN_ADDRESS, COMPONENT }
}

/**
 * Source lines of a core Wasm module, read from `.debug_line`.
 *
 * DWARF counts addresses from the start of the code section's content. `wasm-tools` counts them from the byte after the function
 * count instead. So each sequence of the line table has to prove its base (see [locate]), and no address is taken from a sequence
 * that cannot.
 *
 * Not thread-safe: the line-table units are read when they are needed.
 */
class WasmSourceLines private constructor(private val module: Module?, private val unusable: Reason?) {

    /**
     * The instructions of [line] (1-based), one for each function that has code for it. [match] says whether a DWARF path is the
     * file that is meant. [existingFile] returns the canonical path of the file that a DWARF path means on this machine, or null
     * if there is none: several paths that are not found here can be different files, also if [match] accepts each of them.
     * [isCancelled] is checked at each row of the line table and has to stay true once it was; null is returned only then.
     */
    fun find(
        line: Int,
        isCancelled: () -> Boolean = { false },
        existingFile: (dwarfPath: String) -> String? = { null },
        match: (dwarfPath: String) -> SourceFileMatch,
    ): WasmLineLookup? {
        val module = module ?: return NotFound(unusable ?: Reason.UNREADABLE)
        for (index in module.headers.indices) {
            if (isCancelled()) return null
            readDwarfOrNull { module.unit(index, isCancelled) }
                ?: return if (isCancelled()) null else NotFound(Reason.UNREADABLE)
        }
        val matches = module.paths.associateWith(match)
        val same = matches.filterValues { it == SourceFileMatch.SAME }.keys
        if (same.isEmpty()) {
            return NotFound(if (SourceFileMatch.UNCERTAIN in matches.values) Reason.UNCERTAIN_FILE else module.absent(Reason.FILE_UNKNOWN))
        }
        // Paths that are found here are all the one file that is meant. The others match only by the names of their folders.
        if (same.size > 1 && same.count { existingFile(it) == null } > 1) return NotFound(Reason.UNCERTAIN_FILE)
        val lowestByFunction = HashMap<Int, Int>()
        for (index in module.headers.indices) {
            if (isCancelled()) return null
            val isCertain = readDwarfOrNull { module.collect(index, same, line, lowestByFunction, isCancelled) }
                ?: return if (isCancelled()) null else NotFound(Reason.UNREADABLE)
            if (!isCertain) return NotFound(Reason.UNCERTAIN_ADDRESS)
        }
        if (lowestByFunction.isEmpty()) return NotFound(module.absent(Reason.NO_CODE_ON_LINE))
        val instructions = lowestByFunction.map { (function, offset) ->
            readDwarfOrNull { module.instructionAt(function, offset) } ?: return NotFound(Reason.UNCERTAIN_ADDRESS)
        }
        return Found(instructions.distinct().sorted())
    }

    /** The source position of the code at the module-absolute byte [offset], or null if there is none or it is not certain. */
    fun positionAt(offset: Int): WasmSourcePosition? = module?.let { readDwarfOrNull { it.positionAt(offset) } }

    /** Where the addresses of a sequence point to. */
    private sealed interface Place {
        /** Its addresses count from [base], and all of them are in the code entry [function]. */
        data class InFunction(val function: Int, val base: Int) : Place

        /** The code was removed by a linker, or the sequence has no rows. */
        data object Nowhere : Place

        data object Uncertain : Place
    }

    /** A sequence of the line table without its rows, which can be millions in a unit. [start] is where its opcodes start. */
    private class SequenceSummary(val start: Int?, val place: Place)

    /** [files] by the file index of [LineRow], and the sequences of the unit in their order. */
    private class LineUnit(val files: List<String?>, val sequences: List<SequenceSummary>)

    private class Module(
        private val buffer: CommonByteBuffer,
        private val index: WasmDisassemblyIndex,
        private val resolver: DwarfSourceLocationResolver,
        val headers: List<DwarfLineUnitHeader<*>>,
        /** Whether [headers] are all line tables of the module. Without the others nobody knows which files and lines they have. */
        val isComplete: Boolean,
        codeContent: Int,
    ) {
        private val bases = listOf(codeContent, buffer.duplicate().run { position(codeContent); getULEB128(); position() })
        private val functionByEnd = index.codeEntries.withIndex().associate { (function, entry) -> entry.offset + entry.size to function }
        private val units = arrayOfNulls<LineUnit>(headers.size)
        private val pathPool = HashMap<String, String>()

        /** The paths of all units that were read. */
        val paths: Set<String> get() = pathPool.keys

        /** [reason] says that the line tables lack something. That is proven only if all of them were read. */
        fun absent(reason: Reason): Reason = if (isComplete) reason else Reason.UNREADABLE

        /** The sequences of each function, as pairs of a unit and the sequence in it. */
        private val sequencesByFunction: Map<Int, List<Pair<Int, SequenceSummary>>> by lazy(LazyThreadSafetyMode.NONE) {
            val result = HashMap<Int, MutableList<Pair<Int, SequenceSummary>>>()
            for (unitIndex in headers.indices) {
                val unit = checkNotNull(unit(unitIndex)) { "The read was not cancelled" }
                for (sequence in unit.sequences) {
                    val place = sequence.place as? Place.InFunction ?: continue
                    result.getOrPut(place.function) { mutableListOf() }.add(unitIndex to sequence)
                }
            }
            result
        }

        /** Returns null only if [isCancelled] was true. */
        fun unit(unitIndex: Int, isCancelled: () -> Boolean = { false }): LineUnit? = units[unitIndex] ?: run {
            val sequences = mutableListOf<SequenceSummary>()
            var lowest = ULong.MAX_VALUE
            var highest = ULong.MIN_VALUE
            val isComplete = forEachRow(unitIndex, isCancelled) { sequence, row ->
                if (row.endSequence) {
                    // With an ignored advance the addresses are wrong, and a wrong base can fit them.
                    val place =
                        if (sequence.hasIgnoredAdvance) Place.Uncertain
                        else locate(sequence.address ?: 0UL, lowest..highest, row.offset)
                    sequences += SequenceSummary(sequence.position, place)
                    lowest = ULong.MAX_VALUE
                    highest = ULong.MIN_VALUE
                } else {
                    lowest = minOf(lowest, row.offset)
                    highest = maxOf(highest, row.offset)
                }
                true
            }
            if (!isComplete) return null
            // One producer writes a unit with one base. If the sequences prove different ones, none of them is reliable.
            val isMixed = sequences.mapNotNull { (it.place as? Place.InFunction)?.base }.distinct().size > 1
            val reliable = sequences.map { if (isMixed && it.place is Place.InFunction) SequenceSummary(it.start, Place.Uncertain) else it }
            LineUnit(files(headers[unitIndex]), reliable).also { units[unitIndex] = it }
        }

        /**
         * Puts the rows of the unit for [line] in the file with the [paths] into [lowestByFunction]: the lowest offset for each
         * function. Returns false if the place of such a row is not certain, and null only if [isCancelled] was true.
         */
        fun collect(
            unitIndex: Int,
            paths: Set<String>,
            line: Int,
            lowestByFunction: MutableMap<Int, Int>,
            isCancelled: () -> Boolean,
        ): Boolean? {
            val unit = unit(unitIndex, isCancelled) ?: return null
            if (unit.files.none { it in paths }) return true
            var number = 0
            var isCertain = true
            val isComplete = forEachRow(unitIndex, isCancelled) { _, row ->
                if (row.endSequence) {
                    number++
                } else if (row.line == line && unit.files.getOrNull(row.file) in paths) {
                    // Rows after the last end marker belong to no sequence.
                    when (val place = unit.sequences.getOrNull(number)?.place) {
                        null, Place.Nowhere -> {}
                        Place.Uncertain -> isCertain = false
                        is Place.InFunction -> {
                            val offset = place.base + row.offset.toInt()
                            lowestByFunction[place.function] = minOf(offset, lowestByFunction[place.function] ?: offset)
                        }
                    }
                }
                isCertain
            }
            return if (isComplete) isCertain else null
        }

        /** [offset] if an instruction of [function] starts there, the first instruction for an offset in the locals, or null. */
        fun instructionAt(function: Int, offset: Int): Int? {
            val entry = index.codeEntries[function]
            val firstInstruction = buffer.duplicate().codeEntryOpcodesStart(entry.offset)
            if (offset < firstInstruction) return firstInstruction
            return offset.takeIf { index.disassembleFunction(function).any { row -> row.offset == offset } }
        }

        fun positionAt(offset: Int): WasmSourcePosition? {
            val function = index.functionIndexForOffset(offset)
            var last: LineRow? = null
            var lastOffset = -1
            var lastUnit: LineUnit? = null
            for ((unitIndex, sequence) in sequencesByFunction[function].orEmpty()) {
                val base = (sequence.place as Place.InFunction).base
                forEachRow(unitIndex, start = sequence.start) { _, row ->
                    val rowOffset = base + row.offset.toInt()
                    if (!row.endSequence && rowOffset in lastOffset..offset) {
                        last = row
                        lastOffset = rowOffset
                        lastUnit = unit(unitIndex)
                    }
                    !row.endSequence
                }
            }
            val row = last?.takeIf { it.line > 0 } ?: return null
            return lastUnit?.files?.getOrNull(row.file)?.let { WasmSourcePosition(it, row.line) }
        }

        /** Gives the rows of the unit to [onRow] until it returns false. Returns false if it ended because of [isCancelled]. */
        private fun forEachRow(
            unitIndex: Int,
            isCancelled: () -> Boolean = { false },
            start: Int? = null,
            onRow: (sequence: LineSequenceStart, row: LineRow) -> Boolean,
        ): Boolean {
            var wasCancelled = false
            with(resolver) {
                buffer.duplicate().forEachLineRow(headers[unitIndex], start) { sequence, row ->
                    wasCancelled = isCancelled()
                    !wasCancelled && onRow(sequence, row)
                }
            }
            return !wasCancelled
        }

        /**
         * The place of a sequence that sets the address [start] first, has the addresses [rows] in its rows and ends at [end].
         *
         * A base fits if the end of the sequence is the end of a code entry and all its rows are in the body of that entry. Exactly
         * one base must fit. That an address is the start of an instruction proves nothing: a shifted address can be one too.
         */
        private fun locate(start: ULong, rows: ULongRange, end: ULong): Place {
            if (rows.isEmpty()) return Place.Nowhere
            val fitting = bases.mapNotNull { base -> functionFor(rows, end, base)?.let { Place.InFunction(it, base) } }
            return fitting.singleOrNull() ?: if (fitting.isEmpty() && start in REMOVED_CODE) Place.Nowhere else Place.Uncertain
        }

        private fun functionFor(rows: ULongRange, endOffset: ULong, base: Int): Int? {
            // Every valid address is below the size of the file. This also keeps the sums below within Int.
            val addresses = 0UL..(Int.MAX_VALUE - base).toULong()
            if (endOffset !in addresses || rows.last !in addresses) return null
            val end = base + endOffset.toInt()
            val function = functionByEnd[end] ?: return null
            val bodyStart = buffer.duplicate().run { position(index.codeEntries[function].offset); getULEB128(); position() }
            return function.takeIf { base + rows.first.toInt() >= bodyStart && base + rows.last.toInt() < end }
        }

        private fun files(header: DwarfLineUnitHeader<*>): List<String?> {
            // Version 5 counts the files from 0, the versions before it from 1.
            val fileIndices = when (header) {
                is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V4 -> 0..header.includeFiles.size
                is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V4 -> 0..header.includeFiles.size
                is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V5 -> header.fileNames.indices
                is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V5 -> IntRange.EMPTY // resolveState does not support it
            }
            val names = buffer.duplicate()
            return fileIndices.map { file ->
                with(resolver) { names.resolveState(header, LineRow(0UL, 1, 0, file)) }?.file
                    ?.takeIf { it.isNotBlank() }
                    ?.let { pathPool.getOrPut(it) { it } }
            }
        }
    }

    companion object {
        /** The address of removed code: 0 or, from newer linkers, one of the two highest 32-bit values. */
        private val REMOVED_CODE = setOf(0UL, 0xFFFFFFFFUL, 0xFFFFFFFEUL)

        /** Prepares the search in the module in [buffer]. Never throws: a module that cannot be used gives its reason in [find]. */
        fun create(buffer: CommonByteBuffer): WasmSourceLines =
            readDwarfOrNull { open(buffer) } ?: WasmSourceLines(null, Reason.UNREADABLE)

        private fun open(buffer: CommonByteBuffer): WasmSourceLines? {
            val parsed = (WasmParser().parse(buffer.duplicate()) as? WasmParseSuccess)?.wasmModule
            if (parsed is ComponentModule) return WasmSourceLines(null, Reason.COMPONENT)
            val module = parsed as? WasmModule ?: return null
            val accessor = WasmDwarfAccessor(module)
            val section = accessor.debugLineSection()?.takeIf { it.contentSize > 0 }
                ?: return WasmSourceLines(null, Reason.NO_DEBUG_INFO)
            val codeSection = module.codeSection ?: return null
            val index = WasmDisassemblyIndex.create(buffer) ?: return null
            val scan = with(section) { buffer.duplicate().scanLineUnits() }
            if (scan.units.isEmpty()) return null
            val lines = Module(
                buffer.duplicate(),
                index,
                DwarfSourceLocationResolver(accessor),
                headers = scan.units,
                isComplete = scan.failures.isEmpty(),
                codeContent = codeSection.contentOffset,
            )
            return WasmSourceLines(lines, null)
        }
    }
}
