package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer

/** Address range of a DIE as stored, [high] exclusive. It says nothing about code that the linker removed. */
data class DwarfPcRange(val low: ULong, val high: ULong)

/**
 * True when [lowPc] is what the linker writes for code it removed: 0xFFFFFFFF (-1 as [Int]), or 0 in older versions.
 * 0 is never the start of a function, because the code section begins with the number of functions. For Wasm only: a native
 * function at 0x80000000 or above would count as removed.
 */
fun isRemovedLowPc(lowPc: Int): Boolean = lowPc <= 0

/** The attribute [name] of this DIE. */
fun DebugInformationEntry.findField(name: Attribute): DieField? = attributes.find { it.attribute.name == name }

/** Reads strings, addresses and references of [unit], whose root DIE holds the bases for indexes. */
class DwarfUnitContext(val unit: CompilationUnitHeader<*>, val accessor: DwarfAccessor) {

    // Without the attribute there is no base: a default one is valid only for split DWARF.
    private val stringOffsetsBase = base(Attribute.DW_AT_str_offsetes_base)
    private val addressBase = base(Attribute.DW_AT_addr_base)

    /** Number of indexes of names and addresses that could not be resolved so far. */
    var unresolvedIndexes: Int = 0
        private set

    private fun base(attribute: Attribute): ULong? =
        unit.children.firstOrNull()?.findField(attribute)?.let { dwarfUnsignedValue(it.value) }

    /** The string of [field] in any string form, or null when it cannot be read. */
    fun CommonByteBuffer.string(field: DieField): String? {
        val string = dwarfString(field.form, field.value, accessor) { index ->
            val section = accessor.debugStrOffsetsSection()
            if (section == null || stringOffsetsBase == null) null
            else with(section) { offsetAt(stringOffsetsBase, index, unit.offsetSize.toInt()) }
        }
        if (string == null && field.form.isStringIndex) unresolvedIndexes++
        return string
    }

    /** The string attribute [name] of [die], or null when it is absent or cannot be read. */
    fun CommonByteBuffer.string(die: DebugInformationEntry, name: Attribute): String? = die.findField(name)?.let { string(it) }

    /** The address of [field] in form `addr` or `addrx*`, or null when it cannot be read. */
    fun CommonByteBuffer.address(field: DieField): ULong? = when {
        field.form == Form.DW_FORM_addr -> dwarfUnsignedValue(field.value)
        field.form.isAddressIndex -> dwarfUnsignedValue(field.value)?.let { addressAt(it) }
        else -> null
    }

    /** Entry [index] of `.debug_addr` for this unit. */
    fun CommonByteBuffer.addressAt(index: ULong): ULong? {
        val section = accessor.debugAddrSection()
        val address = if (section == null || addressBase == null) null
        else with(section) { addrx(addressBase, index, unit.addressSize.toInt()) }
        if (address == null) unresolvedIndexes++
        return address
    }

    /** `DW_AT_low_pc` and `DW_AT_high_pc` of [die], or null without a readable range. */
    fun CommonByteBuffer.pcRange(die: DebugInformationEntry): DwarfPcRange? {
        val lowField = die.findField(Attribute.DW_AT_low_pc) ?: return null
        val highField = die.findField(Attribute.DW_AT_high_pc) ?: return null
        val low = address(lowField) ?: return null
        val high = if (highField.form == Form.DW_FORM_addr || highField.form.isAddressIndex) address(highField)
        else dwarfUnsignedValue(highField.value)?.let { low + it }
        return high?.let { DwarfPcRange(low, it) }
    }

    /** Position in the buffer of the DIE that [field] refers to, or null for a reference out of `.debug_info`. */
    fun reference(field: DieField): Int? {
        val base = when (field.form) {
            Form.DW_FORM_ref1, Form.DW_FORM_ref2, Form.DW_FORM_ref4, Form.DW_FORM_ref8, Form.DW_FORM_ref_udata -> unit.offset
            Form.DW_FORM_ref_addr -> accessor.debugInfoSection()?.contentOffset ?: return null
            else -> return null
        }
        val offset = dwarfUnsignedValue(field.value)?.takeIf { it <= (Int.MAX_VALUE - base).toULong() } ?: return null
        return base + offset.toInt()
    }
}

/** The units of one scan with their contexts, and all their DIEs, because a reference can lead into another unit. */
class DwarfUnits(units: List<CompilationUnitHeader<*>>, accessor: DwarfAccessor) {
    val contexts: List<DwarfUnitContext> = units.map { DwarfUnitContext(it, accessor) }.sortedBy { it.unit.offset }

    /** Every DIE by its position in the buffer. */
    val dies: Map<Int, DebugInformationEntry> by lazy {
        buildMap {
            fun addAll(dies: List<DebugInformationEntry>) {
                for (die in dies) {
                    put(die.offset, die)
                    addAll(die.children)
                }
            }
            for (context in contexts) addAll(context.unit.children)
        }
    }

    /** Sum of [DwarfUnitContext.unresolvedIndexes]. */
    val unresolvedIndexes: Int get() = contexts.sumOf { it.unresolvedIndexes }

    /** The context of the unit that contains the DIE at [offset]. */
    fun contextAt(offset: Int): DwarfUnitContext? {
        val index = contexts.binarySearch { it.unit.offset.compareTo(offset) }
        val context = contexts.getOrNull(if (index >= 0) index else -index - 2)
        return context?.takeIf { offset < it.unit.offset + it.unit.next }
    }

    /**
     * The attribute [name] of [die], or of the DIE it was made from: `DW_AT_abstract_origin` is followed, then
     * `DW_AT_specification`. The context belongs to the unit of the DIE that has the attribute.
     *
     * At most [MAX_ORIGIN_CHAIN] DIEs are looked at, so a damaged file with a longer chain, or a ring, cannot block the read.
     */
    fun inherited(die: DebugInformationEntry, context: DwarfUnitContext, name: Attribute): InheritedField? {
        var current = die
        var currentContext = context
        repeat(MAX_ORIGIN_CHAIN) {
            current.findField(name)?.let { return InheritedField(it, currentContext) }
            val origin = current.findField(Attribute.DW_AT_abstract_origin) ?: current.findField(Attribute.DW_AT_specification)
            val target = origin?.let { currentContext.reference(it) } ?: return null
            currentContext = contextAt(target) ?: return null
            current = dies[target] ?: return null
        }
        return null
    }

    /** The string attribute [name] of [die] or its origin, see [inherited]. */
    fun CommonByteBuffer.inheritedString(die: DebugInformationEntry, context: DwarfUnitContext, name: Attribute): String? =
        inherited(die, context, name)?.let { with(it.context) { string(it.field) } }
}

/** Compilers need three: an inlined or concrete function, its abstract instance and the declaration in a class. */
private const val MAX_ORIGIN_CHAIN = 16

/** An attribute together with the context that reads it. */
class InheritedField(val field: DieField, val context: DwarfUnitContext)
