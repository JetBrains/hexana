package org.jetbrains.hexana.debugger.local

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.newvfs.ManagingFS
import com.intellij.platform.dap.DapProcessStarter
import com.intellij.platform.dap.DapStartRequest
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import org.jetbrains.concurrency.rejectedPromise
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.debugger.api.NativeDebugProvider
import org.jetbrains.hexana.debugger.api.NativeDebugTarget
import org.jetbrains.hexana.debugger.askIsApplicable
import org.jetbrains.hexana.debugger.askLineBreakpointType
import org.jetbrains.hexana.debugger.askPrepareTarget
import org.jetbrains.hexana.run.startDebugSessionForRunner
import java.io.IOException
import java.nio.file.Path

private val LOG = logger<NativeDebugRunner>()

private typealias LineType = Class<out XLineBreakpointType<*>>

/** Debugs the run configurations of language plugins that have a [NativeDebugProvider], with lldb-dap. */
internal class NativeDebugRunner : AsyncProgramRunner<RunnerSettings>() {
    override fun getRunnerId(): String = "HexanaNativeDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID &&
            NativeDebugSupport.isSupported() &&
            NativeDebugSupport.PROVIDERS.findFirstSafe { it.askIsApplicable(profile) } != null

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        val project = environment.project
        val profile = environment.runProfile
        if (!TrustedProjects.isProjectTrusted(project)) return refuse(HexanaBundle.message("native.debug.error.untrusted"))
        // It answered in canRun, but it can have stopped since then.
        val (provider, lineType) = provider(profile)
            ?: return refuse(HexanaBundle.message("native.debug.error.provider", profile.name))
        // With a type that is not registered the session would hang or fail with an internal error.
        if (XBreakpointType.EXTENSION_POINT_NAME.extensionList.none { it.javaClass == lineType }) {
            return refuse(HexanaBundle.message("native.debug.error.breakpointType", profile.name, lineType.name))
        }
        FileDocumentManager.getInstance().saveAllDocuments()

        val promise = AsyncPromise<RunContentDescriptor?>()
        object : Task.Backgroundable(project, HexanaBundle.message("native.debug.preparing", profile.name), true) {
            private lateinit var adapter: Path
            private lateinit var arguments: Map<String, Any>

            override fun run(indicator: ProgressIndicator) {
                // Before the build, which can take long.
                adapter = LldbDapLocator.local(indicator).find(Registry.stringValue(LldbDapLocator.OVERRIDE_KEY))
                // The platform can write saved documents to disk later, in the background. The build must not read the old text.
                ManagingFS.getInstance().flushPendingUpdates()
                arguments = when (val target = provider.askPrepareTarget(environment)) {
                    is NativeDebugTarget.LocalProgram -> {
                        LldbDapLaunch.checkProgram(target.commandLine)
                        LldbDapLaunch.arguments(target, sourceMap(project, lineType), SystemInfo.isLinux)
                    }
                }
            }

            override fun onSuccess() {
                // Everything, also a LinkageError: an open promise would leave the configuration "starting".
                try {
                    promise.setResult(if (project.isDisposed) null else start(environment, adapter, lineType, arguments))
                } catch (e: Throwable) {
                    promise.setError(e)
                }
            }

            override fun onCancel() {
                promise.setResult(null)
            }

            override fun onThrowable(error: Throwable) {
                promise.setError(error)
            }
        }.queue()
        return promise
    }

    private fun refuse(message: String): Promise<RunContentDescriptor?> = rejectedPromise(ExecutionException(message))

    /** The provider that builds the program, and the line breakpoint type of its session. */
    private fun provider(profile: RunProfile): Pair<NativeDebugProvider, LineType>? {
        val applicable = mutableListOf<Pair<NativeDebugProvider, LineType>>()
        NativeDebugSupport.PROVIDERS.forEachExtensionSafe {
            if (it.askIsApplicable(profile)) applicable += it to (it.askLineBreakpointType() ?: NativeLineBreakpointType::class.java)
        }
        if (applicable.size > 1) {
            val names = applicable.map { (provider, _) -> provider.javaClass.name }
            LOG.warn("Several plugins debug ${profile.javaClass.name}, the first one is used: $names")
        }
        return applicable.firstOrNull()
    }

    private fun sourceMap(project: Project, lineType: LineType): List<List<String>> {
        val (roots, breakpointFiles) = ReadAction.nonBlocking<Pair<List<String>, List<String>>> {
            val contentRoots = ModuleManager.getInstance(project).modules
                .flatMap { ModuleRootManager.getInstance(it).contentRoots.toList() }
                .filter { it.isInLocalFileSystem }
                .map { it.path }
            val breakpoints = XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints
                .filterIsInstance<XLineBreakpoint<*>>()
                .filter { it.type.javaClass == lineType && it.isEnabled }
                .map { VfsUtilCore.urlToPath(it.fileUrl) }
            contentRoots + listOfNotNull(project.basePath) to breakpoints
        }.executeSynchronously()
        return LldbDapLaunch.sourceMap(roots, breakpointFiles) { path ->
            try {
                Path.of(path).toRealPath().toString()
            } catch (_: IOException) {
                null
            }
        }
    }

    private fun start(
        environment: ExecutionEnvironment,
        adapter: Path,
        lineType: LineType,
        arguments: Map<String, Any>,
    ): RunContentDescriptor? {
        environment.putUserData(ADAPTER_PATH, adapter)
        environment.putUserData(LINE_TYPE, lineType)
        // DapProcessStarter executes the state it gets. The one of the language plugin would start the program a second
        // time, without the debugger.
        val nothing = RunProfileState { _, _ -> null }
        val starter = DapProcessStarter(environment, environment.executor, nothing, LldbDapId, DapStartRequest.Launch, arguments)
        return startDebugSessionForRunner(environment, starter)
    }
}
