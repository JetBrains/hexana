package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer


/** A row of a line table. [sequenceStart] is the offset of the first row of its sequence, the run of rows up to an end. */
data class LineRow(
    val offset: ULong,
    val line: Int,
    val column: Int,
    val file: Int,
    val endSequence: Boolean = false,
    val sequenceStart: ULong = offset,
)

/**
 * One sequence of a line program: its [rows] without the end marker, the address [startOffset] it was given (its first row can
 * have a higher one), and [endOffset], the address after its last instruction.
 */
data class LineSequence(val rows: List<LineRow>, val startOffset: ULong, val endOffset: ULong)

/**
 * Where a sequence of a line program starts: the [position] of its first opcode in the buffer, or null for the first one of the
 * program, and the first [address] that it sets, or null if it has not set any yet. [hasIgnoredAdvance] is true once the sequence
 * had a `DW_LNS_fixed_advance_pc`: the resolver ignores that opcode, so the addresses after it can be too low.
 */
class LineSequenceStart internal constructor(val position: Int?) {
    var address: ULong? = null
        internal set
    var hasIgnoredAdvance: Boolean = false
        internal set
}

class DwarfSourceLocationResolver(val dwarfAccessor: DwarfAccessor) {

    private class LineProgramExecutionState(
        header: DwarfLineUnitHeader<*>,
        var address: ULong = 0UL,
        var line: Int = 1,
        var column: Int = 0,
        var file: Int = 1) {

        private var sequenceStart: ULong? = null

        fun reset() {
            sequenceStart = null
            address = 0UL
            line = 1
            column = 0
            file = 1 // also in DWARF 5, where the files are counted from 0 (section 6.2.2)
        }

        fun toLineRow(endSequence: Boolean = false): LineRow {
            val start = sequenceStart ?: address.also { sequenceStart = it }
            return LineRow(address, line, column, file, endSequence, start)
        }

        private val opcodeBase = header.standardOpcodeLengths.size + 1
        private val minInstLength = header.maximumInstructionsLength.toInt()
        private val lineBase = header.lineBase.toInt()
        private val lineRange = header.lineRange.toInt()

        /** Executes [op] and returns the row that it adds to the table, if any. */
        @OptIn(ExperimentalUnsignedTypes::class)
        fun execute(op: LineProgramOpcode): LineRow? {
            when(op) {
                is LnsSpecialOpcode -> {
                    val adjusted = op.value.toInt() - opcodeBase
                    address += ((adjusted / lineRange) * minInstLength).toULong()
                    line += lineBase + (adjusted % lineRange)
                    return toLineRow()
                }
                is LnsOpcode.DW_LNS_copy -> {
                    return toLineRow()
                }
                is LnsOpcode.DW_LNS_advance_pc -> {
                    address += op.params[0] * minInstLength.toULong()
                }
                is LnsOpcode.DW_LNS_advance_line -> {
                    line += op.params[0].toInt()
                }
                is LnsOpcode.DW_LNS_set_file -> {
                    file = op.params[0].toInt()
                }
                is LnsOpcode.DW_LNS_set_column -> {
                    column = op.params[0].toInt()
                }
                is LnsOpcode.DW_LNS_const_add_pc -> {
                    val adjusted = 255 - opcodeBase
                    address += ((adjusted / lineRange) * minInstLength).toULong()
                }
                is LneOpcode.DW_LNE_set_address -> {
                    address = op.params[0]
                }
                is LneOpcode.DW_LNE_end_sequence -> {
                    return toLineRow(endSequence = true).also { reset() }
                }
                else -> { /* ignore */ }
            }
            return null
        }
    }

    private fun executeProgram(
        header: DwarfLineUnitHeader<*>,
        program: List<LineProgramOpcode>
    ): List<LineRow> {
        val state = LineProgramExecutionState(header)
        return program.mapNotNull(state::execute)
    }

    /**
     * Runs the line program of [header] and gives each row to [onRow], the end markers too, until [onRow] returns false. Keeps no row:
     * a program can have millions of them. [start] is the [LineSequenceStart.position] of the first sequence to run, by default the
     * first of the program. Throws if the program is malformed.
     */
    @OptIn(ExperimentalUnsignedTypes::class)
    fun CommonByteBuffer.forEachLineRow(
        header: DwarfLineUnitHeader<*>,
        start: Int? = null,
        onRow: (sequence: LineSequenceStart, row: LineRow) -> Boolean,
    ) {
        val state = LineProgramExecutionState(header)
        var sequence = LineSequenceStart(start)
        with(header) {
            forEachLineOpcode(start) { op ->
                if (op is LneOpcode.DW_LNE_set_address && sequence.address == null) sequence.address = op.params[0]
                if (op is LnsOpcode.DW_LNS_fixed_advance_pc) sequence.hasIgnoredAdvance = true
                val row = state.execute(op) ?: return@forEachLineOpcode true
                val goesOn = onRow(sequence, row)
                if (row.endSequence) sequence = LineSequenceStart(position())
                goesOn
            }
        }
    }

    /**
     * The rows of the line program of [header], grouped by sequence. Rows after the last end marker belong to no sequence and
     * are left out. Throws if the program is malformed. Large programs need much memory, see [forEachLineRow].
     */
    fun CommonByteBuffer.lineSequences(header: DwarfLineUnitHeader<*>): List<LineSequence> {
        val sequences = mutableListOf<LineSequence>()
        val rows = mutableListOf<LineRow>()
        forEachLineRow(header) { sequence, row ->
            if (row.endSequence) {
                sequences.add(LineSequence(rows.toList(), sequence.address ?: 0UL, row.offset))
                rows.clear()
            } else {
                rows.add(row)
            }
            true
        }
        return sequences
    }

    data class SourceLocation(val file: String, val line: Int, val column: Int)

    /** Source location of the code at [offset]. [sequenceStart] is that of the [LineRow] it comes from. */
    data class AddressSourceLocation(
        val offset: ULong,
        val sourceLocation: SourceLocation,
        val sequenceStart: ULong = offset,
    )

    fun CommonByteBuffer.resolveState(header: DwarfLineUnitHeader<*>, state: LineRow, compDir: String? = null): SourceLocation? {
        return when(header) {
            is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V4 -> {
                (header.includeFiles.getOrNull(state.file - 1) ?: return null).let { fileEntry ->
                    val file = fileEntry.fileName
                    val directory = when(val dirIndex = fileEntry.dirIndex) {
                        0 -> compDir ?: ""
                        else -> header.includeDirectories.getOrNull(dirIndex - 1) ?: ""
                    }
                    SourceLocation(dwarfSourcePath(directory, file), state.line, state.column)
                }
            }
            is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V4 -> {
                (header.includeFiles.getOrNull(state.file - 1) ?: return null).let { fileEntry ->
                    val file = fileEntry.fileName
                    val directory = when (val dirIndex = fileEntry.dirIndex) {
                        0 -> compDir ?: ""
                        else -> header.includeDirectories.getOrNull(dirIndex - 1) ?: ""
                    }
                    SourceLocation(dwarfSourcePath(directory, file), state.line, state.column)
                }

            }
            is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V5 -> {
                val path = dwarf5FilePath(header, state.file) ?: return null
                SourceLocation(path, state.line, state.column)
            }
            is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V5 -> null
        }
    }

    fun CommonByteBuffer.resolveLocations(): List<AddressSourceLocation> {
        val debugInfoSection = dwarfAccessor.debugInfoSection() ?: return emptyList()
        val debugLineSection = dwarfAccessor.debugLineSection() ?: return emptyList()
        val infos = with(debugInfoSection) {
            scanDwarfInfo()
        }
        val lineUnits = with(debugLineSection) {
            scanLineTable()
        }.associateBy { it.contentOffset - debugLineSection.contentOffset }

        return infos.flatMap { info ->
            val context = DwarfUnitContext(info, dwarfAccessor)
            val lineUnitHeader = lineTableOffset(context)?.let { lineUnits[it] }
            lineUnitHeader?.let { unitLocations(context, it) }.orEmpty()
        }.sortedBy { it.offset }
    }

    fun CommonByteBuffer.resolveLineTableLocations(): List<AddressSourceLocation> {
        val debugLineSection = dwarfAccessor.debugLineSection() ?: return emptyList()
        val lineUnits = with(debugLineSection) {
            scanLineTable()
        }
        return lineUnits.flatMap { tableLocations(it).orEmpty() }.sortedBy { it.offset }
    }

    /** Position of the line table of the unit of [context] in `.debug_line`, or null if it has none. */
    fun lineTableOffset(context: DwarfUnitContext): Int? =
        context.unit.children.firstOrNull()?.findField(Attribute.DW_AT_stmt_list)?.intValue

    /** The rows of [lineUnitHeader] inside the address range of the unit of [context], with paths that begin at its `DW_AT_comp_dir`. */
    fun CommonByteBuffer.unitLocations(
        context: DwarfUnitContext,
        lineUnitHeader: DwarfLineUnitHeader<*>,
    ): List<AddressSourceLocation> {
        val cu = context.unit.children.firstOrNull() ?: return emptyList()
        val range = with(context) { pcRange(cu) } ?: return emptyList()
        val compDir = with(context) { string(cu, Attribute.DW_AT_comp_dir) }
        return rows(lineUnitHeader).filter { !it.endSequence && range.contains(it.offset) }.mapNotNull { row ->
            resolveState(lineUnitHeader, row, compDir)?.let { AddressSourceLocation(row.offset, it, row.sequenceStart) }
        }
    }

    /** All rows of [lineUnitHeader], or null if it has rows but the file name of none of them can be read. */
    fun CommonByteBuffer.tableLocations(lineUnitHeader: DwarfLineUnitHeader<*>): List<AddressSourceLocation>? {
        val rows = rows(lineUnitHeader).filter { !it.endSequence && it.line > 0 }
        val locations = rows.mapNotNull { row ->
            readDwarfOrNull { resolveState(lineUnitHeader, row) }?.let { AddressSourceLocation(row.offset, it, row.sequenceStart) }
        }
        return locations.takeIf { it.isNotEmpty() || rows.isEmpty() }
    }

    private fun CommonByteBuffer.rows(lineUnitHeader: DwarfLineUnitHeader<*>): List<LineRow> =
        executeProgram(lineUnitHeader, with(lineUnitHeader) { lineProgram() })

    fun CommonByteBuffer.resolveLocation(offset: Int): SourceLocation? = resolveLocation(offset.toUInt().toULong())

    fun CommonByteBuffer.resolveLocation(offset: ULong): SourceLocation? {
        val debugInfoSection = dwarfAccessor.debugInfoSection() ?: return null
        val infos = with(debugInfoSection){
            scanDwarfInfo()
        }
        val context = infos.map { DwarfUnitContext(it, dwarfAccessor) }.find { context ->
            val cu = context.unit.children.firstOrNull() ?: return@find false
            with(context) { pcRange(cu) }?.contains(offset) == true
        } ?: return null

        val debugLineOffset = lineTableOffset(context) ?: return null
        val debugLineSection = dwarfAccessor.debugLineSection() ?: return null
        val lineUnits = with(debugLineSection) {
            scanLineTable()
        }
        val lineUnitHeader = lineUnits.find { it.contentOffset - debugLineSection.contentOffset == debugLineOffset } ?: return null
        val entry = rows(lineUnitHeader).findLast { !it.endSequence && it.offset <= offset } ?: return null
        val compDir = with(context) { string(context.unit.children.first(), Attribute.DW_AT_comp_dir) }
        return resolveState(lineUnitHeader, entry, compDir)
    }
}

private fun DwarfPcRange.contains(offset: ULong): Boolean = offset >= low && offset < high

internal fun dwarfSourcePath(directory: String, file: String): String {
    val normalizedFile = file.replace('\\', '/')
    if (normalizedFile.isAbsoluteDwarfPath()) return normalizedFile
    val normalizedDirectory = directory.replace('\\', '/')
    val trimmedDirectory = if (normalizedDirectory == "/") normalizedDirectory else normalizedDirectory.trimEnd('/')
    return when {
        trimmedDirectory.isEmpty() -> normalizedFile
        trimmedDirectory == "/" -> "/$normalizedFile"
        else -> "$trimmedDirectory/$normalizedFile"
    }
}

private fun String.isAbsoluteDwarfPath(): Boolean =
    startsWith("/") || (length >= 3 && this[1] == ':' && this[2].isPathSeparator() && this[0].isAsciiLetter())

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private fun Char.isPathSeparator(): Boolean = this == '/' || this == '\\'
