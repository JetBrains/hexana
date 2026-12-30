package org.jetbrains.hexana.shared

/** A kind of debug info that a session can miss. The order is the order in messages. */
enum class WasmDebugInfoPart { SOURCE_POSITIONS, VARIABLES, INLINED_CALLS }

/** Result of reading the debug info of a module: what could be read, and what is missing. */
class WasmDebugInfoLoad<T>(
    /** Null when nothing usable was read. */
    val resolver: T?,
    /** Empty for a module that was read completely or has no debug info. */
    val missing: Set<WasmDebugInfoPart>,
    val failedUnits: Int,
    val firstCause: Throwable?,
)

/**
 * Warning of the VS Code extension about incomplete debug info, or null if nothing is missing. The IntelliJ plugin has its
 * texts in its message bundle.
 *
 * @param fileName name of the module, or null for an attached module without a local file
 * @param isLldbSession whether LLDB runs the session. It reads debug info on its own, so the consequences are not known here
 */
fun WasmDebugInfoLoad<*>.vscodeWarning(fileName: String?, isLldbSession: Boolean): String? {
    if (missing.isEmpty()) return null
    val title = "Debug info of ${fileName ?: "the attached module"} is incomplete."
    if (isLldbSession) {
        return "$title Hexana could not read part of it. LLDB reads debug info on its own. If it cannot read this part either, " +
            "line breakpoints and variables may not work."
    }
    val effect = if (WasmDebugInfoPart.SOURCE_POSITIONS in missing) "Line breakpoints and steps may not work."
    else "Breakpoints and stepping are not affected."
    return "$title Not fully read: ${missingParts()}. $effect"
}

/** One line for a log with the missing parts, the number of failed units and the first cause, or null if nothing is missing. */
fun WasmDebugInfoLoad<*>.logLine(fileName: String?): String? {
    if (missing.isEmpty()) return null
    val cause = firstCause?.let { "; first cause: $it" }.orEmpty()
    return "Debug info of ${fileName ?: "the attached module"} is incomplete: ${missingParts()}; failed units: $failedUnits$cause"
}

private fun WasmDebugInfoLoad<*>.missingParts(): String = WasmDebugInfoPart.entries.filter { it in missing }.joinToString {
    when (it) {
        WasmDebugInfoPart.SOURCE_POSITIONS -> "source positions"
        WasmDebugInfoPart.VARIABLES -> "variables and types"
        WasmDebugInfoPart.INLINED_CALLS -> "inlined calls"
    }
}
