package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.HexanaBundle

/** An LLDB that could not be started or ended at once. Without a process, [exitCode] is null and [reason] says why. */
internal data class LldbStartProblem(val path: String, val exitCode: Int?, val output: String, val reason: String?)

/**
 * Runs `<path> --version`. Null when LLDB ends with 0 or does not end in time.
 * Blocks; not for the EDT. Throws ProcessCanceledException when [indicator] is cancelled.
 */
internal fun findLldbStartProblem(
    path: String,
    indicator: ProgressIndicator? = ProgressManager.getInstance().progressIndicator,
    timeoutMs: Int = 10_000,
    stepText: String = HexanaBundle.message("wasm.lldb.check.progress"),
): LldbStartProblem? {
    indicator?.text = stepText
    val output = try {
        val handler = CapturingProcessHandler(
            GeneralCommandLine(path, "--version")
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
        )
        if (indicator == null) handler.runProcess(timeoutMs) else handler.runProcessWithProgressIndicator(indicator, timeoutMs)
    } catch (e: ExecutionException) {
        return LldbStartProblem(path, exitCode = null, output = "", reason = failureReason(e))
    }
    // The handler kills the process on Cancel and returns normally.
    indicator?.checkCanceled()
    if (output.isTimeout || output.exitCode == 0) return null
    val text = listOf(output.stdout, output.stderr).map { it.trimEnd() }.filter { it.isNotEmpty() }.joinToString("\n")
    return LldbStartProblem(path, output.exitCode, text, reason = null)
}

/**
 * The lines for the user, plain text: what happened, then the next step for [lldb].
 * [afterClearing] is what would be used if the path that gave [lldb] were cleared; null if no path was set.
 */
internal fun LldbStartProblem.describe(lldb: ResolvedLldb, afterClearing: ResolvedLldb?): List<String> {
    if (lldb.source == LldbSource.NOT_FOUND && exitCode == null) return listOf(HexanaBundle.message("wasm.lldb.none"))
    return buildList {
        add(HexanaBundle.message("wasm.lldb.start.failed", path))
        add(describeEnd())
        if (output.isNotEmpty()) addAll(output.lines().take(MAX_OUTPUT_LINES))
        if (exitCode == SIGKILL_EXIT_CODE && SystemInfo.isMac) add(HexanaBundle.message("wasm.lldb.start.signature", path))
        add(nextStep(lldb, afterClearing))
    }
}

/** How LLDB ended, or why it has no process. */
internal fun LldbStartProblem.describeEnd(): String = when {
    exitCode != null && exitCode in SIGNAL_EXIT_CODES && !SystemInfo.isWindows ->
        HexanaBundle.message("wasm.lldb.start.killed", exitCode.toString(), (exitCode - SIGNAL_EXIT_CODE_BASE).toString())
    exitCode != null -> HexanaBundle.message("wasm.lldb.start.exit.code", exitCode.toString())
    // Asked only after the start has failed: on Windows a path without .exe can start although no such file exists.
    !WasmDebugRunner.isLldbCommandMissing(path) -> reason.orEmpty()
    path.contains('/') || path.contains('\\') -> HexanaBundle.message("wasm.lldb.start.no.file")
    else -> HexanaBundle.message("wasm.lldb.start.not.on.path")
}

/** Leads away from the broken [lldb]: clearing its path does not help when the same file is used afterwards. */
private fun nextStep(lldb: ResolvedLldb, afterClearing: ResolvedLldb?): String {
    val same = afterClearing?.takeIf { isSameLldb(it.path, lldb.path) }
    return when (lldb.source) {
        LldbSource.RUN_CONFIGURATION ->
            HexanaBundle.message(if (same == null) "wasm.lldb.next.configuration" else "wasm.lldb.next.configuration.same")
        LldbSource.SETTINGS -> when {
            same == null -> HexanaBundle.message("wasm.lldb.next.settings")
            same.wasiSdkVersion != null -> HexanaBundle.message("wasm.lldb.next.settings.wasisdk", same.wasiSdkVersion.toString())
            else -> HexanaBundle.message("wasm.lldb.next.settings.default")
        }
        LldbSource.WASI_SDK -> HexanaBundle.message("wasm.lldb.next.wasisdk")
        LldbSource.DEFAULT -> HexanaBundle.message("wasm.lldb.next.default")
        LldbSource.NOT_FOUND -> HexanaBundle.message("wasm.lldb.next.none")
    }
}

/** Lines as notification content: each one escaped, joined with <br>. */
internal fun toNotificationContent(lines: List<String>): String = lines.joinToString("<br>") { escapeMarkup(it) }

private const val MAX_OUTPUT_LINES = 10

/** A process killed by a signal has the exit code 128 + signal. */
private const val SIGNAL_EXIT_CODE_BASE = 128
private val SIGNAL_EXIT_CODES = 129..159
private const val SIGKILL_EXIT_CODE = 137
