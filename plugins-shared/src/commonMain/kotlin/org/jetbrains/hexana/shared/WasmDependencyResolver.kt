package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.BinaryProviderType

/**
 * Platform-independent filesystem abstraction used by [WasmDependencyResolver]
 * to scan directories and read files.
 *
 * Each platform provides an adapter:
 * - JVM (IntelliJ): wraps `java.io.File`
 * - JS (VS Code extension): wraps Node.js `fs`/`path`
 */
interface FileSystem {
    /** Lists entries in [dir]. Returns an empty list when the directory is unreadable. */
    fun listEntries(dir: String): List<FileEntry>

    /** Reads a file as a byte array, or `null` if unreadable. */
    fun readFile(path: String): ByteArray?

    /** Returns `true` if [path] exists on the filesystem. */
    fun fileExists(path: String): Boolean

    /** Returns the parent directory of [path]. */
    fun parentDir(path: String): String

    /** Joins path segments. */
    fun joinPath(base: String, child: String): String

    /** Returns the filesystem root of [path] (e.g. `/` or `C:\`). */
    fun pathRoot(path: String): String

    /**
     * Size of [path] when it is a regular file (after following links), or null for a directory,
     * a device, a missing file, or a file system that cannot tell. Callers that read whole files
     * of untrusted name check this first.
     */
    fun regularFileSize(path: String): Long? = null
}

/** A directory entry returned by [FileSystem.listEntries]. */
data class FileEntry(
    val name: String,
    val isDirectory: Boolean,
    val isFile: Boolean,
)

private val WORKSPACE_MARKERS = listOf("Cargo.toml", "package.json", ".git")

/**
 * Directory names never descended into during dependency scanning: build
 * outputs and VCS/tooling metadata that hold no publishable `.wasm`
 * dependencies but can contain tens of thousands of files. Without this,
 * a scan rooted next to a Rust `target/` or a `node_modules/` walks the
 * whole tree on a background thread and can stall the IDE behind a
 * contended read lock (observed as an EDT freeze in the Run toolbar's
 * action-update). Matched case-sensitively against the entry name.
 */
private val SCAN_SKIP_DIRS = setOf(
    "target", "node_modules", ".git", ".gradle", ".idea", "build", "dist", "out", ".cache", ".svn", ".hg",
)

/** Hard bounds on a single [WasmDependencyResolver.resolveViaFilesystem] scan. */
private const val MAX_SCAN_DEPTH = 8
private const val MAX_SCAN_ENTRIES = 20_000

/**
 * Result of a search for the components that provide the imports of another one.
 *
 * @property resolved import name to file path
 * @property openImports imports without a provider, direct and transitive; runtime imports (`wasi:`) are never listed
 * @property skippedFiles files that could have been a provider but could not be read completely; empty when
 *   [openImports] is empty
 */
class DependencySearch(
    val resolved: Map<String, String>,
    val openImports: List<String>,
    val skippedFiles: List<String>,
)

/** On Windows the IDE names files with `/`, while directory listings give `\`. */
internal fun withForwardSlashes(path: String): String = path.replace('\\', '/')

private fun baseName(name: String): String = splitNameAndVersion(name).first

/**
 * Resolves Wasm component dependencies by scanning the filesystem for
 * `.wasm` files whose component exports match the requested import names.
 * Only a component that was read completely can be a provider; any other
 * component file is skipped, and the scan goes on.
 *
 * This is the platform-independent core shared by the IntelliJ plugin
 * (which adds an IDE-index pre-pass) and the VS Code extension.
 */
object WasmDependencyResolver {

    /**
     * Walks up from [wasmFilePath] looking for a directory that contains
     * a workspace marker file (`Cargo.toml`, `package.json`, `.git`).
     */
    fun findWorkspaceRoot(wasmFilePath: String, fs: FileSystem): String? {
        var dir = fs.parentDir(wasmFilePath)
        val root = fs.pathRoot(dir)
        while (dir.isNotEmpty() && dir != root) {
            for (marker in WORKSPACE_MARKERS) {
                if (fs.fileExists(fs.joinPath(dir, marker))) {
                    return dir
                }
            }
            dir = fs.parentDir(dir)
        }
        return null
    }

    /**
     * Determines the directories to scan for dependency Wasm files.
     * Uses the optional [projectBasePath] and walks up from [wasmFilePath]
     * to find a likely workspace root.
     */
    fun buildScanRoots(
        projectBasePath: String?,
        wasmFilePath: String?,
        fs: FileSystem,
    ): List<String> {
        val roots = LinkedHashSet<String>()

        if (projectBasePath != null && fs.listEntries(projectBasePath).isNotEmpty()) {
            roots.add(projectBasePath)
        }

        if (wasmFilePath != null) {
            val workspaceRoot = findWorkspaceRoot(wasmFilePath, fs)
            if (workspaceRoot != null) {
                roots.add(workspaceRoot)
            }
        }

        return roots.toList()
    }

    /**
     * Resolves component dependencies via one filesystem scan, without
     * transitive dependencies.
     *
     * @param importNames the import names that need resolution
     * @param scanRoots   directories to scan for `.wasm` files
     * @param excludePath the path of the main component (excluded from matching, and never read);
     *   `/` and `\` count as the same separator
     * @param fs filesystem access
     */
    fun resolveViaFilesystem(
        importNames: List<String>,
        scanRoots: List<String>,
        excludePath: String?,
        fs: FileSystem,
    ): DependencySearch {
        val needed = importNames.associateBy(::baseName)
        val resolved = mutableMapOf<String, String>()
        val skipped = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        val excluded = excludePath?.let(::withForwardSlashes)

        val budget = ScanBudget()
        for (root in scanRoots) {
            if (resolved.size == needed.size || budget.exhausted) break
            scanDirectory(root, needed, resolved, skipped, visited, excluded, fs, depth = 0, budget = budget)
        }
        return dependencySearch(resolved, importNames, skipped)
    }

    /** The result for [resolved] when the imports [wanted] were searched for and the scan skipped [skipped]. */
    private fun dependencySearch(resolved: Map<String, String>, wanted: Collection<String>, skipped: List<String>): DependencySearch {
        val open = withoutProvider(wanted, resolved.keys.map(::baseName).toSet())
        return DependencySearch(resolved, open, if (open.isEmpty()) emptyList() else skipped.distinctBy(::withForwardSlashes))
    }

    private fun withoutProvider(names: Collection<String>, providedBaseNames: Set<String>): List<String> =
        names.filter { !isRuntimeImport(it) && baseName(it) !in providedBaseNames }.distinct()

    /**
     * Returns the imports that have no provider in [known] (import name to file path): of [names], and of the known
     * components themselves. A known file covers its name when it is a core module or a component that was read
     * completely; any other file covers nothing. Versions are not compared, and runtime imports are never open.
     */
    fun openImports(names: List<String>, known: Map<String, String>, readFile: (path: String) -> ByteArray?): List<String> {
        val provided = mutableSetOf<String>()
        val wanted = names.toMutableList()
        for ((name, path) in known) {
            val bytes = readFile(path) ?: continue
            if (detectBinaryType(bytes) != BinaryProviderType.Wasm) {
                wanted += (readCompleteComponentNames(bytes.toCommonByteBuffer()) ?: continue).imports
            }
            provided += baseName(name)
        }
        return withoutProvider(wanted, provided)
    }

    /** Mutable entry counter shared across a scan's roots; caps total work. */
    private class ScanBudget(var remaining: Int = MAX_SCAN_ENTRIES) {
        val exhausted: Boolean get() = remaining <= 0
    }

    /**
     * Transitively resolves component dependencies, starting from the result
     * of the [direct] search. For each resolved file that is itself a
     * component, its imports are resolved too. Already visited files are
     * skipped to avoid cycles.
     *
     * A provider that can no longer be read completely is taken out of the
     * result: it counts as skipped, and the imports it was chosen for are open.
     */
    fun resolveTransitiveDependencies(
        direct: DependencySearch,
        scanRoots: List<String>,
        excludePath: String?,
        fs: FileSystem,
    ): DependencySearch {
        val allResolved = LinkedHashMap(direct.resolved)
        val open = direct.openImports.toMutableSet()
        val skipped = direct.skippedFiles.toMutableList()
        val visitedPaths = mutableSetOf<String>()
        excludePath?.let { visitedPaths.add(it) }

        val queue = ArrayDeque(direct.resolved.values.distinct())

        while (queue.isNotEmpty()) {
            val depPath = queue.removeFirst()
            if (!visitedPaths.add(depPath)) continue

            val depBytes = fs.readFile(depPath)
            if (depBytes != null && detectBinaryType(depBytes) == BinaryProviderType.Wasm) continue

            val depNames = depBytes?.let { readCompleteComponentNames(it.toCommonByteBuffer()) }
            if (depNames == null) {
                val chosenFor = allResolved.filterValues { it == depPath }.keys
                open += chosenFor
                allResolved -= chosenFor
                skipped += depPath
                continue
            }

            val transImports = mutableListOf<String>()
            for (name in depNames.imports) {
                // An import that is open already was searched for in the same folders.
                if (name in allResolved || name in open || isRuntimeImport(name)) continue
                val sameNameProvider = allResolved.entries.firstOrNull { baseName(it.key) == baseName(name) }?.value
                if (sameNameProvider != null) allResolved[name] = sameNameProvider else transImports += name
            }
            if (transImports.isEmpty()) continue

            val transitive = resolveViaFilesystem(transImports, scanRoots, excludePath, fs)
            for ((name, filePath) in transitive.resolved) {
                allResolved[name] = filePath
                queue.add(filePath)
            }
            open += transitive.openImports
            skipped += transitive.skippedFiles
        }

        return dependencySearch(allResolved, open, skipped)
    }

    /**
     * Convenience method that resolves direct and transitive dependencies
     * in one call.
     */
    fun resolveAllDependencies(
        importNames: List<String>,
        scanRoots: List<String>,
        excludePath: String?,
        fs: FileSystem,
    ): DependencySearch {
        val direct = resolveViaFilesystem(importNames, scanRoots, excludePath, fs)
        return resolveTransitiveDependencies(direct, scanRoots, excludePath, fs)
    }

    /** [excluded] is the path of the main component [withForwardSlashes]. */
    private fun scanDirectory(
        dir: String,
        needed: Map<String, String>,
        resolved: MutableMap<String, String>,
        skipped: MutableList<String>,
        visited: MutableSet<String>,
        excluded: String?,
        fs: FileSystem,
        depth: Int,
        budget: ScanBudget,
    ) {
        if (depth > MAX_SCAN_DEPTH || budget.exhausted) return
        if (!visited.add(dir)) return

        val entries = fs.listEntries(dir)

        for (entry in entries) {
            if (resolved.size >= needed.size || budget.exhausted) return
            budget.remaining--
            val fullPath = fs.joinPath(dir, entry.name)

            if (entry.isDirectory) {
                // Never descend into build-output / VCS trees: they hold no
                // publishable dependencies but can be enormous (see SCAN_SKIP_DIRS).
                if (entry.name in SCAN_SKIP_DIRS) continue
                scanDirectory(fullPath, needed, resolved, skipped, visited, excluded, fs, depth + 1, budget)
            } else if (entry.isFile && entry.name.endsWith(".wasm")) {
                if (withForwardSlashes(fullPath) == excluded) continue
                matchComponentExports(fullPath, needed, resolved, skipped, fs)
            }
        }
    }

    private fun matchComponentExports(
        filePath: String,
        needed: Map<String, String>,
        resolved: MutableMap<String, String>,
        skipped: MutableList<String>,
        fs: FileSystem,
    ) {
        val bytes = fs.readFile(filePath)
        if (bytes != null && detectBinaryType(bytes) != BinaryProviderType.WasmComponent) return

        val names = bytes?.let { readCompleteComponentNames(it.toCommonByteBuffer()) }
        if (names == null) {
            skipped += filePath
            return
        }
        for (exportName in names.exports) {
            val originalImport = needed[baseName(exportName)] ?: continue
            if (originalImport !in resolved) {
                resolved[originalImport] = filePath
            }
        }
    }
}
