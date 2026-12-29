package org.jetbrains.hexana.debugger.local

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.diagnostic.logger
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.debugger.api.NativeDebugTarget
import org.jetbrains.hexana.run.WasmDebugRunner
import java.nio.file.Files
import java.nio.file.Path

/** What lldb-dap gets in the `launch` request. */
internal object LldbDapLaunch {
    /** [sourceMap] has pairs of the real path and the path as the project knows it. */
    fun arguments(target: NativeDebugTarget.LocalProgram, sourceMap: List<List<String>>, isLinux: Boolean): Map<String, Any> = buildMap {
        val line = target.commandLine
        put("program", line.exePath)
        put("args", line.parametersList.list)
        put("cwd", (line.workingDirectory ?: Path.of(line.exePath).parent).toString())
        // A list, because older versions of lldb-dap do not know the object form.
        put("env", line.effectiveEnvironment.map { (name, value) -> "$name=$value" })
        // Some Linux builds of LLDB block without limit in this lookup when they create a target.
        if (isLinux) put("initCommands", listOf(WasmDebugRunner.DISABLE_EXTERNAL_SYMBOL_LOOKUP_COMMAND))
        val beforeRun = listOfNotNull(
            sourceMapCommand(sourceMap),
            target.stopAtFunctions.takeIf { it.isNotEmpty() }?.joinToString(" ", "breakpoint set ") { "--name $it" },
        )
        if (beforeRun.isNotEmpty()) put("preRunCommands", beforeRun)
    }

    /**
     * A command of our own instead of the `sourceMap` argument of lldb-dap: that one puts the paths into the command as
     * they are. Then a quote in one path loses the whole map, and a backslash or a backtick loses its pair without an error.
     */
    private fun sourceMapCommand(sourceMap: List<List<String>>): String? {
        // A line break would end the command, and there is no way to escape it.
        val (usable, unusable) = sourceMap.partition { pair -> pair.none { path -> path.any(Char::isISOControl) } }
        if (unusable.isNotEmpty()) logger<LldbDapLaunch>().warn("No source mapping for paths with control characters: $unusable")
        if (usable.isEmpty()) return null
        return usable.flatten().joinToString(" ", "settings set target.source-map ") { "\"${escape(it)}\"" }
    }

    /** For a quoted argument of an LLDB command. The backslash comes first, because the others add backslashes. */
    private fun escape(path: String): String = path.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`")

    /**
     * Pairs `[real path, path as in the project]` for the folders behind symlinks. [realPath] resolves all links, or
     * returns `null` if the path doesn't exist.
     *
     * The debug information has real paths, but the platform sends the path that the project knows. LLDB takes the first
     * pair that fits, so the longest real path comes first.
     */
    fun sourceMap(roots: List<String>, breakpointFiles: List<String>, realPath: (String) -> String?): List<List<String>> {
        val ofRoots = roots.mapNotNull { root -> realPath(root)?.let { listOf(it, root) } }
        val ofFiles = breakpointFiles.mapNotNull { file -> realPath(file)?.let { linkedFolder(it, file) } }
        return (ofRoots + ofFiles)
            .filter { (real, own) -> real != own }
            .distinctBy { (real, _) -> real }
            .sortedByDescending { (real, _) -> real.length }
    }

    /**
     * Cuts the common end of both paths, or returns `null` if there is none. A side never becomes empty: `/private/tmp/a`
     * and `/tmp/a` give `/private/tmp` and `/tmp`, because `/` would fit every path.
     */
    private fun linkedFolder(real: String, own: String): List<String>? {
        var realEnd = real
        var ownEnd = own
        while (realEnd.substringAfterLast('/') == ownEnd.substringAfterLast('/')) {
            val realParent = realEnd.substringBeforeLast('/')
            val ownParent = ownEnd.substringBeforeLast('/')
            if (realParent.isEmpty() || ownParent.isEmpty()) break
            realEnd = realParent
            ownEnd = ownParent
        }
        return listOf(realEnd, ownEnd).takeIf { realEnd != real }
    }

    /**
     * Refuses what lldb-dap could not start, because 2026.2 leaves an empty session open after a refused launch.
     *
     * @throws ExecutionException with the text for the user if [line] can't be started
     */
    fun checkProgram(line: GeneralCommandLine) {
        val program = Path.of(line.exePath)
        if (!program.isAbsolute || !Files.exists(program)) {
            throw ExecutionException(HexanaBundle.message("native.debug.error.program.missing", line.exePath))
        }
        if (!isExecutableFile(program)) {
            throw ExecutionException(HexanaBundle.message("native.debug.error.program.notExecutable", line.exePath))
        }
        val directory = line.workingDirectory
        if (directory != null && !Files.isDirectory(directory)) {
            throw ExecutionException(HexanaBundle.message("native.debug.error.directory.missing", directory))
        }
    }

    fun isExecutableFile(path: Path): Boolean = Files.isRegularFile(path) && Files.isExecutable(path)
}
