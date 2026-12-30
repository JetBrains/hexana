package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer

/**
 * A single frame in an inlined call chain, representing one
 * `DW_TAG_inlined_subroutine` DIE.
 *
 * @property name the resolved function name (`DW_AT_name` from the abstract
 *           origin), or `null` if unavailable
 * @property linkageName the mangled linkage name (`DW_AT_linkage_name`), or `null`
 * @property callFile the source file path at the call site (`DW_AT_call_file`
 *           resolved via the CU line program), or `null` if unresolvable
 * @property callLine the source line at the call site (`DW_AT_call_line`),
 *           or `null` if absent
 * @property callColumn the source column at the call site (`DW_AT_call_column`),
 *           or `null` if absent
 * @property depth the nesting depth within the containing subprogram; 1 means
 *           directly inlined into the subprogram, 2 means inlined inside another
 *           inlined subroutine, and so on
 */
data class DwarfInlineFrame(
    val name: String?,
    val linkageName: String?,
    val callFile: String?,
    val callLine: Int?,
    val callColumn: Int?,
    val depth: Int,
)

/**
 * Walks `.debug_info` DIE trees and resolves `DW_TAG_inlined_subroutine`
 * entries, providing an API to query the inlined call chain covering a given
 * code offset.
 *
 * The `.debug_info`/`.debug_line` sections are parsed once per extractor
 * instance on the first [inlinedFramesAt] call; subsequent queries reuse the
 * cached per-CU index and only walk the in-memory DIE trees. Debugger pause
 * handling may query from background threads: the cache field is volatile and
 * a lost race merely rebuilds the same immutable index.
 *
 * Only `DW_AT_low_pc`/`DW_AT_high_pc` is supported for
 * PC coverage of inlined subroutines. `DW_AT_ranges` is not yet supported
 * (those inlined subroutines are skipped).
 *
 * @param dwarfAccessor the section accessor for the binary
 * @param units the units of `.debug_info` if they were scanned already
 */
class DwarfInlineFrameExtractor(private val dwarfAccessor: DwarfAccessor, private val units: DwarfUnits? = null) {

    /**
     * The one-time parse result: all units, whose DIE index is global because
     * `DW_FORM_ref_addr` origins may cross CU boundaries, and the line table
     * header of each unit by its `DW_AT_stmt_list`.
     */
    private class InlineIndex(val units: DwarfUnits, val lineHeaders: Map<Int, DwarfLineUnitHeader<*>>)

    /**
     * Parsed index, built on first query. Volatile so concurrent pause
     * handlers see a fully constructed index; a duplicate build is benign.
     */
    @kotlin.concurrent.Volatile
    private var cachedIndex: InlineIndex? = null

    /**
     * Returns the inlined call chain covering [codeOffset], innermost frame
     * first. Returns an empty list when the offset is not covered by any
     * inlined subroutine, or when the DWARF sections are absent.
     *
     * The [codeOffset] space is the same as the `DW_AT_low_pc` values used in
     * the existing [DwarfVariableInfoExtractor] (Code-section-relative).
     *
     * The first call parses the DWARF sections and caches the result; later
     * calls are lookup-only.
     */
    fun CommonByteBuffer.inlinedFramesAt(codeOffset: Int): List<DwarfInlineFrame> {
        val index = cachedIndex
            ?: buildInlineIndex()?.also { cachedIndex = it }
            ?: return emptyList()

        val result = mutableListOf<DwarfInlineFrame>()
        for (context in index.units.contexts) {
            for (topLevelDie in context.unit.children) {
                collectInlinedFrames(topLevelDie, codeOffset, context, index, depth = 0, result)
            }
        }

        // Sort innermost (deepest) first.
        result.sortByDescending { it.depth }
        return result
    }

    /**
     * One-time parse phase: scans `.debug_info` compilation units and the
     * `.debug_line` unit headers. A line table whose header cannot be read is
     * left out. Returns `null` when `.debug_info` is absent.
     */
    private fun CommonByteBuffer.buildInlineIndex(): InlineIndex? {
        val debugInfoSection = dwarfAccessor.debugInfoSection() ?: return null
        val allUnits = units ?: DwarfUnits(with(debugInfoSection) { scanDwarfInfo() }, dwarfAccessor)
        return InlineIndex(allUnits, resolveLineHeaders(dwarfAccessor.debugLineSection()))
    }

    private fun CommonByteBuffer.collectInlinedFrames(
        die: DebugInformationEntry,
        targetOffset: Int,
        context: DwarfUnitContext,
        index: InlineIndex,
        depth: Int,
        result: MutableList<DwarfInlineFrame>,
    ) {
        val innerDepth = when (die.tag) {
            // Only recurse into subprograms whose PC range contains the target.
            Tag.DW_TAG_subprogram -> if (covers(die, targetOffset, context)) depth else return

            Tag.DW_TAG_inlined_subroutine -> {
                if (!covers(die, targetOffset, context)) return
                result.add(buildFrame(die, context, index, depth + 1))
                depth + 1
            }

            // Descend into these containers without incrementing depth.
            Tag.DW_TAG_lexical_block,
            Tag.DW_TAG_compile_unit,
            Tag.DW_TAG_namespace -> depth

            else -> return
        }
        for (child in die.children) {
            collectInlinedFrames(child, targetOffset, context, index, innerDepth, result)
        }
    }

    /**
     * True when the PC range of [die] covers [offset]. False for code that the linker removed, and when either
     * attribute is absent or ranges are used (not yet supported).
     */
    private fun CommonByteBuffer.covers(die: DebugInformationEntry, offset: Int, context: DwarfUnitContext): Boolean {
        val range = with(context) { pcRange(die) } ?: return false
        val lowPc = range.low.toInt()
        return !isRemovedLowPc(lowPc) && offset in lowPc until range.high.toInt()
    }

    private fun CommonByteBuffer.buildFrame(
        die: DebugInformationEntry,
        context: DwarfUnitContext,
        index: InlineIndex,
        depth: Int,
    ): DwarfInlineFrame {
        // Resolve call_file index -> path using the CU's line unit header.
        val lineHeader = context.unit.children.first().findField(Attribute.DW_AT_stmt_list)?.intValue
            ?.let { index.lineHeaders[it] }
        val callFileIndex = die.findField(Attribute.DW_AT_call_file)?.intValue

        return DwarfInlineFrame(
            name = with(index.units) { inheritedString(die, context, Attribute.DW_AT_name) },
            linkageName = with(index.units) { inheritedString(die, context, Attribute.DW_AT_linkage_name) },
            callFile = if (lineHeader != null && callFileIndex != null) resolveFileName(lineHeader, callFileIndex) else null,
            callLine = die.findField(Attribute.DW_AT_call_line)?.intValue,
            callColumn = die.findField(Attribute.DW_AT_call_column)?.intValue,
            depth = depth,
        )
    }

    /**
     * Resolves a line-program file index to a source file path.
     * In DWARF v4 the file table is 1-based; index 0 means the primary source file.
     * In DWARF v5 it is 0-based. DWARF64 v5 line tables are not supported.
     */
    private fun CommonByteBuffer.resolveFileName(header: DwarfLineUnitHeader<*>, fileIndex: Int): String? {
        return when (header) {
            is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V4 -> {
                val idx = if (fileIndex < 1) return null else fileIndex - 1
                val entry = header.includeFiles.getOrNull(idx) ?: return null
                val directory = when (val d = entry.dirIndex) {
                    0 -> ""
                    else -> header.includeDirectories.getOrNull(d - 1) ?: ""
                }
                dwarfPath(directory, entry.fileName)
            }
            is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V4 -> {
                val idx = if (fileIndex < 1) return null else fileIndex - 1
                val entry = header.includeFiles.getOrNull(idx) ?: return null
                val directory = when (val d = entry.dirIndex) {
                    0 -> ""
                    else -> header.includeDirectories.getOrNull(d - 1) ?: ""
                }
                dwarfPath(directory, entry.fileName)
            }
            is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V5 -> dwarf5FilePath(header, fileIndex)
            is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V5 -> null
        }
    }

    private fun CommonByteBuffer.resolveLineHeaders(
        lineSection: DwarfLineSection?,
    ): Map<Int, DwarfLineUnitHeader<*>> {
        lineSection ?: return emptyMap()
        return with(lineSection) { scanLineTable() }
            .associateBy { it.contentOffset - lineSection.contentOffset }
    }
}

private fun dwarfPath(directory: String, fileName: String): String {
    if (fileName.isEmpty()) return directory
    // Windows absolute path: single ASCII letter followed by ':'
    if (fileName.length >= 2 && fileName[0].code in 'A'.code..'z'.code && fileName[1] == ':') {
        return fileName.replace('\\', '/')
    }
    if (directory.isEmpty()) return fileName
    val sep = if (directory.endsWith("/") || directory.endsWith("\\")) "" else "/"
    return (directory + sep + fileName).replace('\\', '/')
}
