package org.jetbrains.hexana.shared

import org.jetbrains.hexana.dwarf.DwarfLineUnitHeader
import org.jetbrains.hexana.dwarf.DwarfSourceLocationResolver
import org.jetbrains.hexana.dwarf.DwarfSourceLocationResolver.AddressSourceLocation
import org.jetbrains.hexana.dwarf.DwarfSubprogramInfo
import org.jetbrains.hexana.dwarf.DwarfUnitContext
import org.jetbrains.hexana.dwarf.DwarfUnits
import org.jetbrains.hexana.dwarf.DwarfVariableInfo
import org.jetbrains.hexana.dwarf.DwarfVariableInfoExtractor
import org.jetbrains.hexana.dwarf.readDwarfOrNull
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.shared.WasmDebugInfoPart.INLINED_CALLS
import org.jetbrains.hexana.shared.WasmDebugInfoPart.SOURCE_POSITIONS
import org.jetbrains.hexana.shared.WasmDebugInfoPart.VARIABLES
import org.jetbrains.hexana.wasm.BaseModule
import org.jetbrains.hexana.wasm.WasmModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor

/**
 * Reads the debug info of a core module for a debug session, unit by unit, and keeps account of what cannot be read.
 *
 * An exception of [checkCancelled] is passed on. It is never taken for a damaged unit.
 */
class WasmDebugInfoReader private constructor(
    val module: BaseModule,
    val buffer: CommonByteBuffer,
    private val checkCancelled: () -> Unit,
) {
    val accessor: WasmDwarfAccessor = WasmDwarfAccessor(module)

    /** Position of the code section's content in the module. Addresses in debug info count from it. */
    val codeSectionOffset: Int get() = (module as? WasmModule)?.codeSection?.contentOffset ?: 0

    private val failedParts = mutableSetOf<WasmDebugInfoPart>()
    private var failedUnits = 0
    private var firstCause: Throwable? = null

    /** The units of `.debug_info`, or null without that section. */
    val units: DwarfUnits? = accessor.debugInfoSection()?.let { section ->
        val scan = with(section) { buffer.scanUnits(checkCancelled) }
        scan.failures.forEach { unitFailed(it.cause, VARIABLES, INLINED_CALLS) }
        DwarfUnits(scan.units, accessor)
    }

    private val lineTables: List<DwarfLineUnitHeader<*>> = accessor.debugLineSection()?.let { section ->
        val scan = with(section) { buffer.scanLineUnits(checkCancelled) }
        scan.failures.forEach { unitFailed(it.cause, SOURCE_POSITIONS) }
        scan.units
    }.orEmpty()

    // Both keep a unit that fails in several passes from being counted twice.
    private val failedContexts = mutableSetOf<DwarfUnitContext>()
    private val failedLineTables = mutableSetOf<Int>()

    /** What is missing after everything that was read so far. */
    val missing: Set<WasmDebugInfoPart>
        get() = WasmDebugInfoPart.entries.filterTo(LinkedHashSet()) { it in failedParts || (it == VARIABLES && unresolvedIndexes > 0) }

    private val unresolvedIndexes: Int get() = units?.unresolvedIndexes ?: 0

    private fun unitFailed(cause: Throwable, vararg parts: WasmDebugInfoPart) {
        failedParts += parts
        failedUnits++
        if (firstCause == null) firstCause = cause
    }

    private var cancelled = false

    /** [checkCancelled] inside the guard of [readUnits], which passes the exception on. */
    private fun checkCancelledInUnit() {
        cancelled = true
        checkCancelled()
        cancelled = false
    }

    /** All functions, those that the linker removed included. */
    fun readSubprograms(): List<DwarfSubprogramInfo> {
        val extractor = DwarfVariableInfoExtractor(accessor, ::checkCancelledInUnit)
        return readUnits { units, context -> with(extractor) { buffer.extractSubprograms(units, context) } }
    }

    /** All variables outside of functions. */
    fun readGlobalVariables(): List<DwarfVariableInfo> {
        val extractor = DwarfVariableInfoExtractor(accessor, ::checkCancelledInUnit)
        return readUnits { units, context -> with(extractor) { buffer.extractGlobalVariables(units, context) } }
    }

    private fun <T> readUnits(read: (DwarfUnits, DwarfUnitContext) -> List<T>): List<T> {
        val units = units ?: return emptyList()
        return units.contexts.flatMap { context ->
            checkCancelled()
            readDwarfOrNull(
                onFailure = {
                    if (cancelled) throw it
                    if (failedContexts.add(context)) unitFailed(it, VARIABLES, INLINED_CALLS)
                },
                block = { read(units, context) },
            ).orEmpty()
        }
    }

    /** Rows inside the address range of a unit. Their paths begin at the unit's compilation folder. */
    fun readUnitLocations(): List<AddressSourceLocation> {
        val lineSection = accessor.debugLineSection() ?: return emptyList()
        val resolver = DwarfSourceLocationResolver(accessor)
        val tablesByOffset = lineTables.associateBy { it.contentOffset - lineSection.contentOffset }
        return units?.contexts.orEmpty().flatMap { context ->
            checkCancelled()
            val table = resolver.lineTableOffset(context)?.let { tablesByOffset[it] }
            table?.let { readLineTable(it) { with(resolver) { buffer.unitLocations(context, table) } } }.orEmpty()
        }.sortedBy { it.offset }
    }

    /** The rows of every line table, also of those that no readable unit refers to. */
    fun readLineTableLocations(): List<AddressSourceLocation> {
        val resolver = DwarfSourceLocationResolver(accessor)
        return lineTables.flatMap { table ->
            checkCancelled()
            readLineTable(table) {
                with(resolver) { buffer.tableLocations(table) } ?: throw IllegalArgumentException("No row of the line table has a file name")
            }.orEmpty()
        }.sortedBy { it.offset }
    }

    private fun <T> readLineTable(table: DwarfLineUnitHeader<*>, read: () -> T): T? = readDwarfOrNull(
        onFailure = { if (failedLineTables.add(table.contentOffset)) unitFailed(it, SOURCE_POSITIONS) },
        block = read,
    )

    /** Ranges of the function bodies from the code section, or null if it is absent or cannot be read. */
    internal fun readFunctionBodies(): WasmFunctionBodies? {
        val section = (module as? WasmModule)?.codeSection ?: return null
        return readDwarfOrNull {
            WasmFunctionBodies(with(section) { buffer.scanOffsets() }.map { entry ->
                buffer.position(entry.offset)
                buffer.getULEB128() // size of the body
                val start = buffer.position() - section.contentOffset
                val end = entry.offset + entry.size - section.contentOffset
                start.toULong() until end.toULong()
            })
        }
    }

    fun <T> result(resolver: T?): WasmDebugInfoLoad<T> {
        val cause = firstCause ?: unresolvedIndexes.takeIf { it > 0 }
            ?.let { IllegalArgumentException("$it indexes of names or addresses could not be resolved") }
        return WasmDebugInfoLoad(resolver, missing, failedUnits, cause)
    }

    companion object {
        /** Returns null if [wasmBytes] are not a readable module, or if the module has no debug info. */
        fun open(wasmBytes: ByteArray, checkCancelled: () -> Unit = {}): WasmDebugInfoReader? {
            checkCancelled()
            val buffer = wasmBytes.toCommonByteBuffer()
            val module = readDwarfOrNull { (WasmParser().parse(buffer) as? WasmParseSuccess)?.wasmModule as? BaseModule } ?: return null
            val accessor = WasmDwarfAccessor(module)
            if (accessor.debugInfoSection() == null && accessor.debugLineSection() == null) return null
            return WasmDebugInfoReader(module, buffer, checkCancelled)
        }
    }
}

/** Ranges of the function bodies, ascending, counted from the content of the code section. */
internal class WasmFunctionBodies(private val ranges: List<ULongRange>) {
    /** Index of the body that contains [offset]. The size field in front of a body does not belong to it. */
    fun indexAt(offset: ULong): Int? = ranges.binarySearch { range ->
        when {
            range.last < offset -> -1
            range.first > offset -> 1
            else -> 0
        }
    }.takeIf { it >= 0 }
}

/**
 * The rows that belong to code of the module. A linker leaves the rows of functions it removed in the table, at a placeholder
 * address or near it. A row counts if it and the first row of its sequence lie in a function body. With placeholder 0 the
 * later rows of a removed function can lie in real bodies, so the row alone does not decide.
 */
internal fun List<AddressSourceLocation>.inFunctionBodies(bodies: WasmFunctionBodies?): List<AddressSourceLocation> =
    if (bodies == null) this else filter { bodies.indexAt(it.sequenceStart) != null && bodies.indexAt(it.offset) != null }
