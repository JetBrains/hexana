package org.jetbrains.hexana.debugger.local

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.debugger.local.LldbDapLaunch.isExecutableFile
import org.jetbrains.hexana.run.WasmDebugRunner
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Finds lldb-dap. The parameters are what the search asks the computer for: the folder to take as `/`, the lookup on
 * `PATH`, and the developer folder of Xcode.
 */
internal class LldbDapLocator(
    private val isMac: Boolean,
    private val root: Path,
    private val findInPath: (String) -> Path?,
    private val developerFolder: () -> Path?,
) {
    /**
     * [override] is the value of the registry key [OVERRIDE_KEY], empty if it is not set.
     *
     * @throws ExecutionException with the text for the user if there is no lldb-dap or [override] is wrong
     */
    fun find(override: String): Path {
        if (override.isNotEmpty()) {
            return Path.of(override).takeIf(::isExecutableFile)
                ?: throw ExecutionException(HexanaBundle.message("native.debug.error.adapter.override", OVERRIDE_KEY, override))
        }
        val places = sequence {
            findInPath(NAME)?.let { yield(it) }
            yieldAll(if (isMac) macPlaces() else linuxPlaces())
        }
        return places.firstOrNull(::isExecutableFile) ?: throw ExecutionException(
            if (isMac) HexanaBundle.message("native.debug.error.adapter.missing.mac", OVERRIDE_KEY)
            else HexanaBundle.message("native.debug.error.adapter.missing.linux", OVERRIDE_KEY),
        )
    }

    /** Without `xcrun`: it opens an installation dialog if there are no developer tools. */
    private fun macPlaces(): Sequence<Path> = sequence {
        developerFolder()?.let { yield(it.resolve("usr/bin/$NAME")) }
        yield(root.resolve("Library/Developer/CommandLineTools/usr/bin/$NAME"))
        for (prefix in listOf("opt/homebrew", "usr/local")) {
            for (formula in listOf("lldb", "llvm")) yield(root.resolve("$prefix/opt/$formula/bin/$NAME"))
        }
    }

    private fun linuxPlaces(): Sequence<Path> = sequence {
        yieldAll(WasmDebugRunner.discoverVersionedFiles(root.resolve("usr/bin").toFile(), "$NAME-").map(Path::of))
        yieldAll(WasmDebugRunner.discoverVersionedFiles(root.resolve("usr/lib").toFile(), "llvm-").map { Path.of(it, "bin", NAME) })
    }

    companion object {
        const val OVERRIDE_KEY: String = "hexana.native.debugger.lldbDap"

        private const val NAME = "lldb-dap"
        private const val XCODE_SELECT_TIMEOUT_MS = 10_000L

        /** The search on this computer. [indicator] cancels it. */
        fun local(indicator: ProgressIndicator): LldbDapLocator = LldbDapLocator(
            SystemInfo.isMac,
            Path.of("/"),
            { PathEnvironmentVariableUtil.findInPath(it)?.toPath() },
            { developerFolder(Path.of("/usr/bin/xcode-select"), indicator) },
        )

        /**
         * The folder that [xcodeSelect] prints for `-p`, or `null` if it fails or does not end within [timeoutMs].
         *
         * @throws com.intellij.openapi.progress.ProcessCanceledException if [indicator] is canceled
         */
        fun developerFolder(xcodeSelect: Path, indicator: ProgressIndicator, timeoutMs: Long = XCODE_SELECT_TIMEOUT_MS): Path? {
            // The time limit of the platform counts its polling steps, which take much longer on a loaded computer.
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val untilDeadline = object : ProgressIndicator by indicator {
                override fun isCanceled(): Boolean = indicator.isCanceled || System.nanoTime() >= deadline
            }
            val output = try {
                CapturingProcessHandler(GeneralCommandLine(xcodeSelect.toString(), "-p"))
                    .runProcessWithProgressIndicator(untilDeadline)
            } catch (_: ExecutionException) {
                return null
            }
            // A canceled search must end as canceled, not as "lldb-dap is missing".
            indicator.checkCanceled()
            if (output.isCancelled || output.exitCode != 0) return null
            return output.stdout.trim().takeIf { it.isNotEmpty() }?.let(Path::of)
        }
    }
}
