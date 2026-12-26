package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.hexana.HexViewStateHolder
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.nativebin.JVM_FILE_SYSTEM
import org.jetbrains.hexana.toCommonByteBuffer
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.BinaryProviderType
import org.jetbrains.hexana.providers.BinaryVirtualFileProvider
import org.jetbrains.hexana.providers.WasmBinaryProviderSelector
import org.jetbrains.hexana.shared.DependencySearch
import org.jetbrains.hexana.shared.WasmCommandLine
import org.jetbrains.hexana.shared.WasmRunInput
import org.jetbrains.hexana.shared.WasmDependencyResolver as SharedResolver
import org.jetbrains.hexana.shared.detectBinaryType
import org.jetbrains.hexana.shared.readCompleteComponentNames
import org.jetbrains.hexana.shared.skippedFilesMessage
import java.io.File
import java.io.IOException

enum class WasmRunMode {
    RUN, DEBUG
}

enum class PopupMode {
    RUN_AND_DEBUG, RUN_ONLY, DEBUG_ONLY
}

fun runWasmConfiguration(
    project: Project,
    file: VirtualFile,
    exportName: String,
    programArgs: String,
    wasmTimeArgs: String,
    engine: WasmEngine = WasmEngine.DEFAULT,
    mode: WasmRunMode = WasmRunMode.RUN,
    nodeOptions: String? = null,
): RunnerAndConfigurationSettings {
    val runManager = RunManager.getInstance(project)
    val configurationType = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
    val factory = configurationType.configurationFactories.first { it is WasmConfigurationFactory }

    val configName = "${file.nameWithoutExtension}::${exportName}"
    val expectedWasmtimeOptions = if (engine == WasmEngine.WASMTIME) wasmTimeArgs else ""
    val expectedNodeOptions = if (engine == WasmEngine.NODE_JS) nodeOptions ?: "" else ""
    val nodeOptionsOverrideProvided = nodeOptions != null

    fun wasmConfiguration(settings: RunnerAndConfigurationSettings): WasmRunConfiguration? =
        settings.configuration as? WasmRunConfiguration

    fun isCompatible(settings: RunnerAndConfigurationSettings): Boolean {
        if (settings.type != configurationType) return false
        val config = wasmConfiguration(settings) ?: return false
        return config.wasmFilePath == file.path &&
                config.wasmtimeOptions == expectedWasmtimeOptions &&
                config.engine == engine &&
                when (engine) {
                    WasmEngine.NODE_JS -> !nodeOptionsOverrideProvided || config.nodeOptions == expectedNodeOptions
                    else -> config.nodeOptions == expectedNodeOptions
                }
    }

    val selected = runManager.selectedConfiguration
    val compatible = runManager.allSettings.filter(::isCompatible)
    val existing = compatible.firstOrNull { it.name == configName }
        ?: compatible.firstOrNull { it === selected }
        ?: compatible.firstOrNull { wasmConfiguration(it)?.exportName == exportName }
        ?: compatible.firstOrNull()

    val settings = existing ?: runManager.createConfiguration(configName, factory).also { newSettings ->
        (newSettings.configuration as WasmRunConfiguration).apply {
            wasmFilePath = file.path
            workingDirectory = file.parent?.path ?: ""
            wasmtimeOptions = expectedWasmtimeOptions
            this.nodeOptions = expectedNodeOptions
            this.engine = engine
        }
        runManager.addConfiguration(newSettings)
    }

    (settings.configuration as? WasmRunConfiguration)?.apply {
        programArguments = programArgs
        this.exportName = exportName
        this.engine = engine
        wasmtimeOptions = expectedWasmtimeOptions
        when (engine) {
            WasmEngine.NODE_JS -> {
                if (nodeOptionsOverrideProvided || existing == null) {
                    this.nodeOptions = expectedNodeOptions
                }
            }
            else -> this.nodeOptions = expectedNodeOptions
        }
    }

    doRun(file, project, settings, runManager, mode)
    return settings
}

fun runWasmFile(binaryProvider: BinaryProvider, state: HexViewStateHolder, engine: WasmEngine = WasmEngine.DEFAULT, mode: WasmRunMode = WasmRunMode.RUN) {
    val project = state.project
    val file = (binaryProvider as? BinaryVirtualFileProvider)?.file ?: return
    val runManager = RunManager.getInstance(project)
    val configurationType = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
    val factory = configurationType.configurationFactories.first { it is WasmConfigurationFactory }

    // Reuse existing configuration for this file if one exists
    val existing = runManager.allSettings.firstOrNull { settings ->
        settings.type == configurationType &&
                (settings.configuration as? WasmRunConfiguration)?.let { config ->
                    config.wasmFilePath == file.path &&
                            config.engine == engine
                } == true
    }

    val settings = existing ?: runManager.createConfiguration(file.nameWithoutExtension, factory).also { newSettings ->
        (newSettings.configuration as WasmRunConfiguration).apply {
            wasmFilePath = file.path
            workingDirectory = file.parent?.path ?: ""
            this.engine = engine
        }
        runManager.addConfiguration(newSettings)
    }

    (settings.configuration as? WasmRunConfiguration)?.apply {
        this.engine = engine
    }

    doRun(file, project, settings, runManager, mode)
}


private fun executorForMode(mode: WasmRunMode): Executor = when (mode) {
    WasmRunMode.RUN -> DefaultRunExecutor.getRunExecutorInstance()
    WasmRunMode.DEBUG -> DefaultDebugExecutor.getDebugExecutorInstance()
}

private fun doRun(file: VirtualFile, project: Project, settings: RunnerAndConfigurationSettings, runManager: RunManager, mode: WasmRunMode = WasmRunMode.RUN) {
    ProgressManager.getInstance().run(object : Task.Backgroundable(project, HexanaBundle.message("wasm.resolving.dependencies"), true) {
        private lateinit var search: DependencySearch

        override fun run(indicator: ProgressIndicator) {
            val wasmBuffer = try {
                file.toCommonByteBuffer()
            } catch (e: IOException) {
                throw unreadableFile(e)
            }
            search = WasmDependencyResolver.resolveDependencies(wasmBuffer ?: throw unreadableFile(), project, excludeFile = file)
        }

        override fun onSuccess() {
            (settings.configuration as? WasmRunConfiguration)?.dependencies =
                search.resolved.map { (name, path) -> "$name=$path" }

            runManager.selectedConfiguration = settings
            val executor = executorForMode(mode)
            val environment = ExecutionEnvironmentBuilder.createOrNull(executor, settings)?.build()
            if (environment == null) {
                // Reports that there is no runner.
                ProgramRunnerUtil.executeConfiguration(settings, executor)
                return
            }
            environment.putUserData(DEPENDENCY_SEARCH, search)
            ProgramRunnerUtil.executeConfiguration(environment, true, true)
        }

        override fun onThrowable(error: Throwable) {
            LOG.warn("Cannot run ${file.path}", error)
            notifyStartFailed(project, file.name, error)
        }
    })
}

private val LOG = Logger.getInstance("org.jetbrains.hexana.run.WasmRunUtil")

/** The search made before the start, for exactly this one start. */
private val DEPENDENCY_SEARCH = Key.create<DependencySearch>("hexana.run.dependency.search")

/** Takes the search out of the environment, so that a rerun with the same environment searches again. */
internal fun takeDependencySearch(environment: ExecutionEnvironment): DependencySearch? =
    environment.getUserData(DEPENDENCY_SEARCH)?.also { environment.putUserData(DEPENDENCY_SEARCH, null) }

fun runCommandLine(runtimeExecutable: String, cmdLine: WasmCommandLine): OSProcessHandler {
    val commandLine = GeneralCommandLine().apply {
        exePath = runtimeExecutable
        addParameters(cmdLine.arguments)

        if (cmdLine.workingDirectory != null) {
            withWorkDirectory(cmdLine.workingDirectory)
        }

        withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
    }

    val handler = OSProcessHandler(commandLine)
    ProcessTerminatedListener.attach(handler)
    return handler
}

/** Reads files through [JVM_FILE_SYSTEM], each one once. For a single start, because files change between starts. */
internal fun rememberingReader(): (path: String) -> ByteArray? {
    val contents = mutableMapOf<String, ByteArray?>()
    return { path ->
        if (path !in contents) contents[path] = JVM_FILE_SYSTEM.readFile(path)
        contents[path]
    }
}

/**
 * The dependencies for a process start, as import name to file path.
 *
 * Without a [handedOver] search, the files stored in the configuration are checked: a file that is missing or cannot
 * be read completely is dropped, and only the imports without a provider are searched for. When an import of a
 * component stays open and files were skipped, a notification names them. The start goes on.
 *
 * On the UI thread the work runs in the background under a cancellable modal progress.
 *
 * @param handedOver the search made for this start already, see [takeDependencySearch]
 * @param readFile reads the stored files; the caller can pass its own reader to use the contents again
 * @throws ExecutionException when nothing is stored and the imports of the started file cannot be read
 */
fun resolveDeps(
    configuration: WasmRunConfiguration,
    wasmBuffer: CommonByteBuffer?,
    project: Project,
    handedOver: DependencySearch? = null,
    readFile: (path: String) -> ByteArray? = rememberingReader(),
): Map<String, String> {
    val stored = configuration.dependencies
        .mapNotNull { entry ->
            val parts = entry.split("=", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }
        .toMap()
    if (wasmBuffer == null) return stored

    fun resolve(): Map<String, String> {
        val search = handedOver ?: searchForStart(configuration, stored, wasmBuffer, project, readFile)
        reportSkippedFiles(search, configuration, wasmBuffer, project)
        return search.resolved
    }
    if (handedOver != null || !ApplicationManager.getApplication().isDispatchThread) return resolve()
    return ProgressManager.getInstance().runProcessWithProgressSynchronously(
        ThrowableComputable<Map<String, String>, ExecutionException> { resolve() },
        HexanaBundle.message("wasm.resolving.dependencies"),
        true,
        project,
    )
}

private fun searchForStart(
    configuration: WasmRunConfiguration,
    stored: Map<String, String>,
    wasmBuffer: CommonByteBuffer,
    project: Project,
    readFile: (path: String) -> ByteArray?,
): DependencySearch {
    val wasmFilePath = LocalFileSystem.getInstance().findFileByPath(configuration.wasmFilePath)?.path
        ?: FileUtil.toSystemIndependentName(configuration.wasmFilePath)
    if (stored.isEmpty()) {
        return WasmDependencyResolver.resolveDependencies(wasmBuffer, project, wasmFilePath = wasmFilePath)
    }

    val usable = stored.filterValues { path -> readFile(path)?.let(::isUsableDependency) == true }
    val isComponent = isComponent(wasmBuffer)
    val ownImports = if (isComponent) readableImportNames(wasmBuffer) else null
    val open = SharedResolver.openImports(ownImports ?: stored.keys.toList(), usable, readFile)
    if (open.isEmpty()) return DependencySearch(usable, emptyList(), emptyList())

    val search = WasmDependencyResolver.search(open, usable, project, wasmFilePath, followImports = isComponent)
    if (search.openImports.isEmpty()) return search
    val dropped = stored.values - usable.values.toSet()
    return DependencySearch(
        search.resolved,
        search.openImports,
        (dropped + search.skippedFiles).distinctBy(FileUtil::toSystemIndependentName),
    )
}

private fun isComponent(wasmBuffer: CommonByteBuffer): Boolean =
    WasmBinaryProviderSelector.select(wasmBuffer) == BinaryProviderType.WasmComponent

/** A core module, or a component that was read completely. */
private fun isUsableDependency(bytes: ByteArray): Boolean =
    detectBinaryType(bytes) == BinaryProviderType.Wasm || readCompleteComponentNames(bytes.toCommonByteBuffer()) != null

private fun readableImportNames(wasmBuffer: CommonByteBuffer): List<String>? =
    try {
        WasmDependencyResolver.componentImportNames(wasmBuffer)
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: Exception) {
        LOG.warn("The imports of the started file could not be read, the stored dependencies are used", e)
        null
    }

private fun reportSkippedFiles(
    search: DependencySearch,
    configuration: WasmRunConfiguration,
    wasmBuffer: CommonByteBuffer,
    project: Project,
) {
    if (search.openImports.isEmpty() || search.skippedFiles.isEmpty()) return
    val scanRoots = WasmDependencyResolver.buildScanRoots(project.basePath, configuration.wasmFilePath)
    val message = skippedFilesMessage(search, scanRoots) ?: return
    LOG.warn("${configuration.wasmFilePath}: no provider for ${search.openImports}, skipped unreadable files: ${search.skippedFiles}")
    // Only components are searched for, and usual imports of a core module such as `env` never have one, so the
    // notification would appear at nearly every start and point at the wrong cause.
    if (isComponent(wasmBuffer)) notifySkippedFiles(project, File(configuration.wasmFilePath).name, message)
}
