package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.crossSectionOperation

/**
 * Describes a variable or formal parameter extracted from DWARF `.debug_info`.
 *
 * @property name the variable name (`DW_AT_name`, also from the origin of the DIE) or `null` if absent
 * @property declFile the source file index (`DW_AT_decl_file`)
 * @property declLine the source line number (`DW_AT_decl_line`)
 * @property typeOffset the offset of the type DIE from [DwarfSubprogramInfo.cuOffset] (`DW_AT_type`)
 * @property location the decoded location description, or `null` if no
 *           `DW_AT_location` attribute was present (variable optimized away)
 *           or it was not read ([locationUnread]).
 *           When the variable uses a location list, this is the first entry's
 *           location (for backward compatibility).
 * @property locationList the location list when `DW_AT_location` references
 *           a `.debug_loc` entry, without entries that could not be read. Empty
 *           when the location is a single expression.
 * @property isParameter `true` when the DIE tag is `DW_TAG_formal_parameter`
 */
data class DwarfVariableInfo(
    val name: String?,
    val declFile: Int?,
    val declLine: Int?,
    val typeOffset: Int?,
    val location: DwarfLocationDescription?,
    val locationList: List<DwarfLocationListEntry> = emptyList(),
    val isParameter: Boolean,
    /** `true` for a variable below `DW_TAG_inlined_subroutine`. */
    val fromInlinedCall: Boolean = false,
    /** `true` when the DIE has `DW_AT_location` but Hexana did not read it. */
    val locationUnread: Boolean = false,
)

/**
 * Describes a subprogram (function) extracted from DWARF `.debug_info`.
 *
 * @property name the function name (`DW_AT_name`, also from the origin of the DIE) or `null` if absent
 * @property linkageName the linkage name (`DW_AT_linkage_name`, also from the origin) or `null`
 * @property lowPc the start code address (`DW_AT_low_pc`)
 * @property highPc the end code address (`DW_AT_high_pc`)
 * @property frameBase the decoded frame base expression (`DW_AT_frame_base`), or `null`
 * @property frameBaseList the full location list for the frame base, if it uses a
 *           `.debug_loc` reference. Empty when the frame base is a single expression.
 * @property variables the local variables and parameters declared in this subprogram
 */
data class DwarfSubprogramInfo(
    val name: String?,
    val linkageName: String?,
    val lowPc: Int?,
    val highPc: Int?,
    val frameBase: DwarfLocationDescription?,
    val frameBaseList: List<DwarfLocationListEntry> = emptyList(),
    val variables: List<DwarfVariableInfo>,
    /**
     * Absolute buffer offset of the compilation unit header this subprogram
     * belongs to. CU-relative reference values (`DW_FORM_ref4`, e.g.
     * [DwarfVariableInfo.typeOffset]) resolve to `cuOffset + value`.
     */
    val cuOffset: Int? = null,
)

/**
 * Walks the DWARF `.debug_info` DIE tree and extracts variable location
 * metadata from `DW_TAG_subprogram`, `DW_TAG_variable`, and
 * `DW_TAG_formal_parameter` entries.
 *
 * This extractor decodes `DW_AT_location` and `DW_AT_frame_base`
 * attributes using [DwarfExpressionParser], including the Wasm-specific
 * `DW_OP_WASM_location` extension.
 *
 * Name, linkage name and type come from `DW_AT_abstract_origin` or `DW_AT_specification` when the DIE itself has none.
 * Addresses and locations never do.
 *
 * [checkCancelled] is called after every 1000 entries; what it throws leaves the extraction.
 */
class DwarfVariableInfoExtractor(private val dwarfAccessor: DwarfAccessor, private val checkCancelled: () -> Unit = {}) {

    private var entries = 0

    private fun onEntry() {
        if (++entries % ENTRIES_BETWEEN_CANCEL_CHECKS == 0) checkCancelled()
    }

    /**
     * Extracts all subprograms with their variables from the DWARF info. Functions that the linker removed are included,
     * see [isRemovedLowPc].
     *
     * @return a list of [DwarfSubprogramInfo] entries, one per function
     */
    fun CommonByteBuffer.extractSubprograms(): List<DwarfSubprogramInfo> {
        val units = scanUnits()
        return units.contexts.flatMap { extractSubprograms(units, it) }
    }

    /** The subprograms of the unit of [context], which is one of [units]. */
    fun CommonByteBuffer.extractSubprograms(units: DwarfUnits, context: DwarfUnitContext): List<DwarfSubprogramInfo> =
        buildList { context.unit.children.forEach { collectSubprograms(it, units, context, this) } }

    /**
     * Extracts all variables (from all subprograms) across all compilation units.
     */
    fun CommonByteBuffer.extractAllVariables(): List<DwarfVariableInfo> {
        return extractSubprograms().flatMap { it.variables }
    }

    /**
     * Extracts file-scope (global) variables declared directly under
     * `DW_TAG_compile_unit`, outside any `DW_TAG_subprogram`.
     */
    fun CommonByteBuffer.extractGlobalVariables(): List<DwarfVariableInfo> {
        val units = scanUnits()
        return units.contexts.flatMap { extractGlobalVariables(units, it) }
    }

    /** The file-scope variables of the unit of [context], which is one of [units]. */
    fun CommonByteBuffer.extractGlobalVariables(units: DwarfUnits, context: DwarfUnitContext): List<DwarfVariableInfo> =
        context.unit.children.flatMap { it.children }
            .filter { it.tag == Tag.DW_TAG_variable }
            .map { extractVariable(it, units, context, frameBaseUnread = false, fromInlinedCall = false) }

    /**
     * Finds the subprogram containing the given code offset and returns
     * its variables. Returns an empty list if no match is found.
     *
     * Functions that the linker removed are skipped. The check is for Wasm only: a native function at 0x80000000 or above
     * would count as removed, see [isRemovedLowPc].
     *
     * @param codeOffset a Code-section-relative instruction offset
     */
    fun CommonByteBuffer.extractVariablesAtOffset(codeOffset: Int): List<DwarfVariableInfo> {
        val subprograms = extractSubprograms()
        return subprograms
            .filter { sp ->
                val low = sp.lowPc ?: return@filter false
                val high = sp.highPc ?: return@filter false
                !isRemovedLowPc(low) && codeOffset in low until high
            }
            .flatMap { it.variables }
    }

    private fun CommonByteBuffer.scanUnits(): DwarfUnits {
        val units = dwarfAccessor.debugInfoSection()?.let { with(it) { scanDwarfInfo() } }.orEmpty()
        return DwarfUnits(units, dwarfAccessor)
    }

    private fun CommonByteBuffer.collectSubprograms(
        die: DebugInformationEntry,
        units: DwarfUnits,
        context: DwarfUnitContext,
        result: MutableList<DwarfSubprogramInfo>,
    ) {
        onEntry()
        if (die.tag == Tag.DW_TAG_subprogram) {
            result.add(extractSubprogram(die, units, context))
        }
        // Recurse into children (lexical blocks, inlined subroutines, namespaces, etc.)
        for (child in die.children) {
            collectSubprograms(child, units, context, result)
        }
    }

    private fun CommonByteBuffer.extractSubprogram(
        die: DebugInformationEntry,
        units: DwarfUnits,
        context: DwarfUnitContext,
    ): DwarfSubprogramInfo {
        val frameBase = extractLocation(die, Attribute.DW_AT_frame_base, context)
        val variables = mutableListOf<DwarfVariableInfo>()
        collectVariables(die, units, context, frameBase.unread, fromInlinedCall = false, variables)

        return DwarfSubprogramInfo(
            name = with(units) { inheritedString(die, context, Attribute.DW_AT_name) },
            linkageName = with(units) { inheritedString(die, context, Attribute.DW_AT_linkage_name) },
            lowPc = die.findField(Attribute.DW_AT_low_pc)?.let { with(context) { address(it) } }?.toInt(),
            highPc = with(context) { pcRange(die) }?.high?.toInt(),
            frameBase = frameBase.location,
            frameBaseList = frameBase.list,
            variables = variables,
            cuOffset = context.unit.offset,
        )
    }

    private fun CommonByteBuffer.collectVariables(
        die: DebugInformationEntry,
        units: DwarfUnits,
        context: DwarfUnitContext,
        frameBaseUnread: Boolean,
        fromInlinedCall: Boolean,
        result: MutableList<DwarfVariableInfo>,
    ) {
        for (child in die.children) {
            when (child.tag) {
                Tag.DW_TAG_variable, Tag.DW_TAG_formal_parameter -> {
                    result.add(extractVariable(child, units, context, frameBaseUnread, fromInlinedCall))
                }
                Tag.DW_TAG_lexical_block, Tag.DW_TAG_inlined_subroutine -> {
                    // Recurse into lexical blocks and inlined calls
                    val inlined = fromInlinedCall || child.tag == Tag.DW_TAG_inlined_subroutine
                    collectVariables(child, units, context, frameBaseUnread, inlined, result)
                }
                else -> {}
            }
        }
    }

    private fun CommonByteBuffer.extractVariable(
        die: DebugInformationEntry,
        units: DwarfUnits,
        context: DwarfUnitContext,
        frameBaseUnread: Boolean,
        fromInlinedCall: Boolean,
    ): DwarfVariableInfo {
        onEntry()
        val location = extractLocation(die, Attribute.DW_AT_location, context, frameBaseUnread)
        val type = units.inherited(die, context, Attribute.DW_AT_type)?.let { it.context.reference(it.field) }

        return DwarfVariableInfo(
            name = with(units) { inheritedString(die, context, Attribute.DW_AT_name) },
            declFile = die.findField(Attribute.DW_AT_decl_file)?.intValue,
            declLine = die.findField(Attribute.DW_AT_decl_line)?.intValue,
            typeOffset = type?.let { it - context.unit.offset },
            location = location.location,
            locationList = location.list,
            isParameter = die.tag == Tag.DW_TAG_formal_parameter,
            fromInlinedCall = fromInlinedCall,
            locationUnread = location.unread,
        )
    }

    /** [location] is that of the first entry if there is a [list]. [unread] tells a location that was not read from none. */
    private class ReadLocation(
        val location: DwarfLocationDescription?,
        val list: List<DwarfLocationListEntry> = emptyList(),
        val unread: Boolean = false,
    )

    /**
     * Extracts a location attribute that may be either an inline expression
     * (`DW_FORM_exprloc` / `DW_FORM_block*`) or a reference into the
     * `.debug_loc` section (`DW_FORM_sec_offset` / `DW_FORM_data4`).
     *
     * An expression that could not be read completely is unread, and so is one relative to an unread frame base.
     */
    private fun CommonByteBuffer.extractLocation(
        die: DebugInformationEntry,
        attr: Attribute,
        context: DwarfUnitContext,
        frameBaseUnread: Boolean = false,
    ): ReadLocation {
        val field = die.findField(attr) ?: return ReadLocation(null)
        val addressSize = context.unit.addressSize.toInt()
        fun isRead(location: DwarfLocationDescription) = !location.isUnread &&
            !(frameBaseUnread && location.operations.any { it is DwarfExprOp.FrameBaseOffset })

        // Inline expression (DW_FORM_exprloc, DW_FORM_block*)
        if (field.value is ByteArray) {
            val location = readDwarfOrNull {
                DwarfExpressionParser.parse(field.value, addressSize) { index -> with(context) { addressAt(index) } }
            }
            return if (location != null && isRead(location)) ReadLocation(location) else ReadLocation(null, unread = true)
        }

        // Location list reference (DW_FORM_sec_offset, DW_FORM_data4, etc.). DWARF 5 has .debug_loclists instead.
        val offset = when (field.form) {
            Form.DW_FORM_sec_offset, Form.DW_FORM_data4, Form.DW_FORM_data8 -> field.intValue
            else -> null
        }
        val section = dwarfAccessor.debugLocSection()
        val entries = if (offset == null || section == null || context.unit.version >= 5) emptyList()
        else crossSectionOperation {
            readDwarfOrNull { readLocationList(section, offset, addressSize) }.orEmpty().filter { isRead(it.location) }
        }
        return ReadLocation(entries.firstOrNull()?.location, entries, unread = entries.isEmpty())
    }
}
