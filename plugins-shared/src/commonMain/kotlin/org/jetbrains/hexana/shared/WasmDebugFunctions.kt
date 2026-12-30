package org.jetbrains.hexana.shared

import org.jetbrains.hexana.dwarf.DwarfExprOp
import org.jetbrains.hexana.dwarf.DwarfLocationDescription
import org.jetbrains.hexana.dwarf.DwarfSubprogramInfo
import org.jetbrains.hexana.dwarf.DwarfVariableInfo
import org.jetbrains.hexana.dwarf.isRemovedLowPc

/**
 * Lookup of the functions in the debug info of a module, by name and by address. Functions that the linker removed are left
 * out. Addresses count from the content of the code section.
 *
 * @param variablesMissing whether some functions could not be read. "Not found" proves nothing then, so a name must match
 *        exactly and only once, and an address decides before a name.
 */
class WasmDebugFunctions(subprograms: List<DwarfSubprogramInfo>, private val variablesMissing: Boolean) {

    val all: List<DwarfSubprogramInfo> = subprograms.filterNot { function -> function.lowPc?.let { isRemovedLowPc(it) } == true }

    /** The function whose code contains [codeOffset]. */
    fun at(codeOffset: Int): DwarfSubprogramInfo? = all.firstOrNull { function ->
        val low = function.lowPc ?: return@firstOrNull false
        val high = function.highPc ?: return@firstOrNull false
        codeOffset in low until high
    }

    /** Whether a function has exactly this source or linkage name. V8 puts a `$` in front of a name. */
    fun contains(functionName: String?): Boolean = functionName != null && all.any { it.isNamed(functionName) }

    /** The only function with exactly this name, or null if there is none or more than one. */
    fun singleNamed(functionName: String): DwarfSubprogramInfo? = all.singleOrNull { it.lowPc != null && it.isNamed(functionName) }

    /**
     * Source names of the Wasm locals of a function by index.
     *
     * The function is found by its name. If functions are missing, one that contains [codeOffset] is taken, whatever its name.
     */
    fun localNames(functionName: String?, codeOffset: Int? = null): Map<Long, String> {
        val functions = when {
            variablesMissing && codeOffset != null -> listOfNotNull(at(codeOffset))
            else -> named(functionName)
        }
        val result = mutableMapOf<Long, String>()
        for (function in functions) addLocalNames(function, result)
        return result
    }

    /** Source names of the Wasm locals of the function that contains [codeOffset]. */
    fun localNamesAt(codeOffset: Int): Map<Long, String> =
        buildMap { at(codeOffset)?.let { addLocalNames(it, this) } }

    /**
     * True if a variable of the function itself could not be read, so its list of variables is not complete. The function is
     * found by [codeOffset] if there is one, otherwise by its name.
     */
    fun hasUnreadVariables(functionName: String?, codeOffset: Int? = null): Boolean {
        val functions = if (codeOffset != null) listOfNotNull(at(codeOffset)) else named(functionName)
        return functions.any { hasUnreadVariables(it) }
    }

    private fun hasUnreadVariables(function: DwarfSubprogramInfo): Boolean =
        function.ownVariables.any { it.locationUnread || (variablesMissing && it.name == null) }

    private fun addLocalNames(function: DwarfSubprogramInfo, result: MutableMap<Long, String>) {
        // An abstract instance or a declaration has no code, so its variables have no locals.
        if (function.lowPc == null) return
        val variables = function.ownVariables
        for (variable in variables) {
            val name = variable.name ?: continue
            val operation = variable.effectiveLocation?.operations?.firstOrNull()
            if (operation is DwarfExprOp.WasmLocal && operation.index !in result) result[operation.index] = name
        }
        // Rust keeps parameters in memory (DW_OP_fbreg). In Wasm, parameters are the first locals in the order of their
        // declaration, then come the others. With an unread variable the positions could be wrong.
        if (result.isEmpty() && !hasUnreadVariables(function)) {
            val (parameters, locals) = variables.partition { it.isParameter }
            (parameters + locals).mapNotNull { it.name }.forEachIndexed { index, name -> result[index.toLong()] = name }
        }
    }

    /** Functions by name. Exact matches of the source name come before the linkage name, and a common beginning is the last resort. */
    private fun named(functionName: String?): List<DwarfSubprogramInfo> {
        if (functionName == null) return emptyList()
        if (variablesMissing) return listOfNotNull(singleNamed(functionName))
        val normalizedName = functionName.removePrefix("$")

        // V8 reports Wasm functions by their export name. That is the linkage name of a wasm-bindgen wrapper, but the source
        // name of the real function.
        val byName = all.filter { it.name == functionName || it.name == normalizedName }
        if (byName.isNotEmpty()) return byName

        val byLinkageName = all.filter { it.linkageName == functionName || it.linkageName == normalizedName }
        if (byLinkageName.isNotEmpty()) return byLinkageName

        return all.filter { function ->
            listOfNotNull(function.name, function.linkageName).any { functionName.startsWith(it) || normalizedName.startsWith(it) }
        }
    }

    private fun DwarfSubprogramInfo.isNamed(functionName: String): Boolean {
        val normalizedName = functionName.removePrefix("$")
        return name == functionName || name == normalizedName || linkageName == functionName || linkageName == normalizedName
    }
}

/** The variables of the function without those of the calls that are inlined into it. */
val DwarfSubprogramInfo.ownVariables: List<DwarfVariableInfo> get() = variables.filterNot { it.fromInlinedCall }

/** The location of the variable, or the first one of its location list. */
internal val DwarfVariableInfo.effectiveLocation: DwarfLocationDescription?
    get() = location ?: locationList.firstOrNull()?.location
