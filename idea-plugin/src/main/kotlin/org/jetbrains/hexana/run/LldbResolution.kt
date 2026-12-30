package org.jetbrains.hexana.run

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Why an LLDB is used. [NOT_FOUND]: nothing is set and this computer has none; the path is then the bare command name. */
internal enum class LldbSource { RUN_CONFIGURATION, SETTINGS, WASI_SDK, DEFAULT, NOT_FOUND }

/** The LLDB of the chosen wasi-sdk; exists only while that file is on disk. */
internal data class WasiSdkLldb(val version: Int, val path: String)

/** The LLDB that debugging uses, and the reason. [wasiSdkVersion] is set only for [LldbSource.WASI_SDK]. */
internal data class ResolvedLldb(val path: String, val source: LldbSource, val wasiSdkVersion: Int? = null)

/**
 * The first of: run configuration, settings, chosen wasi-sdk, default. Blank paths do not count.
 * A set path that is a bare command name is replaced by the file [findInPath] gives, and stays as typed if there is none.
 * By default that searches the folders of PATH, which can block; not for the EDT.
 */
internal fun resolveLldb(
    configurationPath: String?,
    settingsPath: String?,
    wasiSdk: WasiSdkLldb?,
    findInPath: (String) -> String? = WasmDebugRunner::findInPath,
    findDefault: () -> String?,
): ResolvedLldb {
    configurationPath.trimmedOrNull()?.let {
        return ResolvedLldb(WasmDebugRunner.displayedPath(it, findInPath), LldbSource.RUN_CONFIGURATION)
    }
    settingsPath.trimmedOrNull()?.let {
        return ResolvedLldb(WasmDebugRunner.displayedPath(it, findInPath), LldbSource.SETTINGS)
    }
    wasiSdk?.let { return ResolvedLldb(it.path, LldbSource.WASI_SDK, it.version) }
    findDefault()?.let { return ResolvedLldb(it, LldbSource.DEFAULT) }
    return ResolvedLldb(WasmDebugRunner.DEFAULT_LLDB_PATH, LldbSource.NOT_FOUND)
}

private fun String?.trimmedOrNull(): String? = this?.trim()?.ifEmpty { null }

/** Whether both paths lead to the same file. Equal normalized paths do, also when the file is gone. Never throws. */
internal fun isSameLldb(first: String, second: String): Boolean = try {
    val firstPath = Path.of(first.trim()).normalize()
    val secondPath = Path.of(second.trim()).normalize()
    firstPath == secondPath || Files.isSameFile(firstPath, secondPath)
} catch (_: InvalidPathException) {
    false
} catch (_: IOException) {
    false
}
