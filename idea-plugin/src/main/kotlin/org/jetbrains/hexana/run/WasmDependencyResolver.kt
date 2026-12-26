package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.WasmIndexId
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.providers.BinaryProviderType
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.providers.WasmBinaryProviderSelector
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.nativebin.JVM_FILE_SYSTEM
import org.jetbrains.hexana.shared.DependencySearch
import org.jetbrains.hexana.shared.FileEntry
import org.jetbrains.hexana.shared.FileSystem
import org.jetbrains.hexana.shared.WasmDependencyResolver as SharedResolver
import org.jetbrains.hexana.shared.readCompleteComponentNames
import org.jetbrains.hexana.shared.splitNameAndVersion
import org.jetbrains.hexana.toCommonByteBuffer
import org.jetbrains.hexana.wit.processIndexEntries
import java.io.File
import java.io.IOException

/**
 * Resolves wasm module import names to project files via [WasmIndexId],
 * falling back to a filesystem scan when the IDE index does not cover the
 * dependency files.
 *
 * For each distinct import name, the resolver first queries the file-based
 * index for a wasm component that exports that name. When the index lookup
 * does not find a match, it scans the project directory and the parent
 * directories of the main wasm file for `.wasm` components whose exports
 * satisfy the import.
 *
 * Component dependencies are resolved transitively: when a resolved
 * dependency is itself a component with imports, those imports are also
 * resolved so that composition tools receive the full dependency graph.
 *
 * A component that cannot be read completely is never a dependency. It is
 * skipped, and the result names it when an import stays open.
 */
internal object WasmDependencyResolver {

    /**
     * The file system of one search. Every directory and every file is a point where a cancelled search ends.
     *
     * @property indexed files found through the index, by path; they need not be on the disk
     */
    private class SearchFileSystem(private val indexed: Map<String, VirtualFile>) : FileSystem by JVM_FILE_SYSTEM {
        override fun listEntries(dir: String): List<FileEntry> {
            ProgressManager.checkCanceled()
            return JVM_FILE_SYSTEM.listEntries(dir)
        }

        override fun readFile(path: String): ByteArray? {
            ProgressManager.checkCanceled()
            val file = indexed[path]
            if (file == null || file.fileSystem.protocol == LocalFileSystem.PROTOCOL) return JVM_FILE_SYSTEM.readFile(path)
            return try {
                file.contentsToByteArray()
            } catch (_: IOException) {
                null
            }
        }
    }

    /**
     * Resolves dependencies for a wasm file, auto-detecting whether it is
     * a core module or component. Component dependencies are resolved
     * transitively so that the full dependency graph is available for
     * composition.
     *
     * @param wasmFilePath path of the wasm file, which is never its own dependency
     * @throws ExecutionException when the imports of the wasm file itself cannot be read
     */
    fun resolveDependencies(
        wasmBuffer: CommonByteBuffer,
        project: Project,
        excludeFile: VirtualFile? = null,
        wasmFilePath: String? = excludeFile?.path,
    ): DependencySearch {
        val isComponent = WasmBinaryProviderSelector.select(wasmBuffer) == BinaryProviderType.WasmComponent
        val importNames = try {
            if (isComponent) componentImportNames(wasmBuffer) else coreImportModuleNames(wasmBuffer)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            val fileName = wasmFilePath?.let { File(it).name }.orEmpty()
            throw ExecutionException(HexanaBundle.message("hexana.notification.run.reason.imports", fileName), e)
        }
        return search(importNames, emptyMap(), project, wasmFilePath, followImports = isComponent)
    }

    /**
     * Searches for the providers of [openImports] next to those that are [known] already (import name to file path);
     * the known ones stay in the result. The IDE file index is asked first, then the folders are scanned for the
     * non-runtime imports that remain without a provider.
     *
     * @param followImports whether the imports of the providers, known and found, are resolved too
     */
    fun search(
        openImports: List<String>,
        known: Map<String, String>,
        project: Project,
        wasmFilePath: String?,
        followImports: Boolean,
    ): DependencySearch {
        val scanRoots = buildScanRoots(project.basePath, wasmFilePath)
        val (indexed, unreadable) = resolveViaIndex(openImports, project, wasmFilePath)
        val fileSystem = SearchFileSystem(indexed.values.associateBy { it.path })

        val unresolved = openImports.filter { it !in indexed && !isRuntimeImport(it) }
        val viaFolders = SharedResolver.resolveViaFilesystem(unresolved, scanRoots, wasmFilePath, fileSystem)
        val skipped = viaFolders.openImports.flatMap { unreadable[it].orEmpty() } + viaFolders.skippedFiles
        val direct = DependencySearch(
            resolved = known + indexed.mapValues { it.value.path } + viaFolders.resolved,
            openImports = viaFolders.openImports,
            skippedFiles = skipped.distinctBy(FileUtil::toSystemIndependentName),
        )
        if (!followImports) return direct
        return SharedResolver.resolveTransitiveDependencies(direct, scanRoots, wasmFilePath, fileSystem)
    }

    /** The import names of the component in [wasmBuffer], or an empty list when it is none. Fails when one cannot be read. */
    fun componentImportNames(wasmBuffer: CommonByteBuffer): List<String> =
        WasmComponentBinaryProvider(wasmBuffer.duplicate()).imports.map { it.importName }.distinct()

    private fun coreImportModuleNames(wasmBuffer: CommonByteBuffer): List<String> {
        if (WasmBinaryProviderSelector.select(wasmBuffer) != BinaryProviderType.Wasm) return emptyList()
        val provider = WasmBinaryProvider(wasmBuffer.duplicate())
        return if (provider.canProvideWasmModule()) provider.imports.map { it.prefix }.distinct() else emptyList()
    }

    /** What the index gave: the provider of each name, and the unreadable files that were offered for a name without one. */
    private data class IndexResult(val resolved: Map<String, VirtualFile>, val unreadable: Map<String, List<String>>)

    /**
     * Takes the first indexed file that exports the name and was read completely. The index also knows
     * the readable exports of a file with an unreadable one, but those are for navigation: a dependency
     * is never taken from a part of a list.
     */
    private fun resolveViaIndex(names: List<String>, project: Project, wasmFilePath: String?): IndexResult {
        val candidates = ReadAction.compute<Map<String, List<VirtualFile>>, RuntimeException> {
            val scope = GlobalSearchScope.everythingScope(project)
            names.associateWith { name ->
                val (lookupName, _) = splitNameAndVersion(name)
                buildList {
                    processIndexEntries(WasmIndexId, lookupName, scope) { file, _ ->
                        if (file.path != wasmFilePath) add(file)
                        true
                    }
                }
            }
        }

        // Files are read outside the read action above, and each one at most once.
        val states = mutableMapOf<VirtualFile, CandidateState>()
        val resolved = mutableMapOf<String, VirtualFile>()
        val unreadable = mutableMapOf<String, List<String>>()
        for ((name, files) in candidates) {
            val provider = files.firstOrNull { states.getOrPut(it) { stateOf(it) } == CandidateState.COMPLETE }
            if (provider != null) {
                resolved[name] = provider
            } else {
                unreadable[name] = files.filter { states[it] == CandidateState.UNREADABLE }.map { it.path }
            }
        }
        return IndexResult(resolved, unreadable)
    }

    private enum class CandidateState { COMPLETE, UNREADABLE, NO_COMPONENT }

    private fun stateOf(file: VirtualFile): CandidateState {
        ProgressManager.checkCanceled()
        val buffer = try {
            file.toCommonByteBuffer()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return when {
            buffer == null -> CandidateState.UNREADABLE
            WasmBinaryProviderSelector.select(buffer) != BinaryProviderType.WasmComponent -> CandidateState.NO_COMPONENT
            readCompleteComponentNames(buffer) == null -> CandidateState.UNREADABLE
            else -> CandidateState.COMPLETE
        }
    }

    /**
     * Determines the directories to scan for dependency wasm files.
     * Uses the project base path and walks up from the main wasm file
     * to find a likely workspace root (directory containing `Cargo.toml`,
     * `package.json`, or `.git`).
     */
    internal fun buildScanRoots(projectBasePath: String?, wasmFilePath: String?): List<String> {
        return SharedResolver.buildScanRoots(projectBasePath, wasmFilePath, JVM_FILE_SYSTEM)
    }

    internal fun findWorkspaceRoot(wasmFile: File): File? {
        val result = SharedResolver.findWorkspaceRoot(wasmFile.absolutePath, JVM_FILE_SYSTEM)
        return result?.let { File(it) }
    }

    internal fun isRuntimeImport(name: String): Boolean =
        org.jetbrains.hexana.shared.isRuntimeImport(name)
}
