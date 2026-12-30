package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.util.io.BaseOutputReader
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import org.jetbrains.hexana.shared.WasmDebugInfoLoad
import org.jetbrains.hexana.shared.WasmRunInput
import org.jetbrains.hexana.shared.buildWasmtimeGdbArgs
import org.jetbrains.hexana.shared.looksLikeWamrDebugNotSupported
import org.jetbrains.hexana.toCommonByteBuffer
import org.jetbrains.hexana.wasisdk.WasiSdkOffer
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch

/**
 * A [GenericProgramRunner] that handles the **Debug** executor for
 * [WasmRunConfiguration] when the selected engine is **Wasmtime** or
 * **WAMR**.
 *
 * ### Wasmtime
 * Launches `wasmtime run -g <host>:<port> module.wasm` which starts the
 * built-in gdbstub guest debugger (wasmtime 44+), then launches LLDB
 * separately and connects via
 * `process connect --plugin wasm connect://<host>:<port>`.
 * LLDB reads DWARF directly from the wasm module; stepping is per wasm
 * instruction and PCs encode the wasm byte offset in their low 32 bits.
 * The legacy native flow (lldb wrapping wasmtime with the GDB JIT loader)
 * is kept in [doExecuteWasmtime] but no longer routed to.
 *
 * ### WAMR
 * Launches `iwasm -g=<host>:<port> module.wasm` which starts a GDB
 * remote debug stub, then launches LLDB separately and connects to
 * the stub via `process connect --plugin wasm connect://<host>:<port>`.
 */
class WasmDebugRunner internal constructor(
    /** Null: the limits of the selected runtime. */
    private val limits: DebugStartLimits?,
) : GenericProgramRunner<RunnerSettings>() {

    /** For the platform. */
    constructor() : this(null)

    override fun getRunnerId(): String = RUNNER_ID

    override fun canRun(executorId: String, profile: RunProfile): Boolean {
        if (executorId != DefaultDebugExecutor.EXECUTOR_ID) return false
        val config = profile as? WasmRunConfiguration ?: return false
        return config.engine == WasmEngine.WASMTIME || config.engine == WasmEngine.WAMR
    }

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        val configuration = environment.runProfile as? WasmRunConfiguration
            ?: throw ExecutionException("Expected WasmRunConfiguration")

        return reportingFailures(configuration.wasmFilePath) {
            when (configuration.engine) {
                WasmEngine.WASMTIME -> doExecuteWasmtimeGdb(configuration, environment)
                WasmEngine.WAMR -> doExecuteWamr(configuration, environment)
                else -> throw ExecutionException("Debug is not supported for ${configuration.engine.displayName}")
            }
        }
    }

    private fun doExecuteWasmtime(
        configuration: WasmRunConfiguration,
        environment: ExecutionEnvironment,
    ): RunContentDescriptor? {
        // Pre-compute DWARF resolver in a modal progress task so that
        // file I/O does not block the EDT. The modal dialog pumps UI
        // events, keeping the IDE responsive.
        val dwarfResolver = ProgressManager.getInstance()
            .runProcessWithProgressSynchronously(
                ThrowableComputable { loadDebugInfo(configuration)?.resolver },
                "Preparing Wasmtime debug session\u2026",
                true,
                environment.project,
            )

        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                val buildResult = WasmtimeDebugCommandLineState.buildWasmtimeArguments(configuration, environment)
                val wasmtimePath = configuration.wasmtimePath.ifBlank {
                    WasmRuntimeSettings.getInstance().effectiveWasmtimePath()
                }

                val lldbExe = resolveLldb(configuration).path
                val commandLine = GeneralCommandLine().apply {
                    exePath = lldbExe
                    addParameters(
                        buildWasmtimeLldbParameters(
                            wasmtimePath = wasmtimePath,
                            wasmtimeArguments = buildResult.arguments,
                        ),
                    )

                    val workDir = configuration.workingDirectory.ifBlank { null }
                    if (workDir != null) {
                        withWorkDirectory(workDir)
                    }
                    withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
                }

                LOG.info("Starting LLDB: ${commandLine.commandLineString}")

                val processHandler = OSProcessHandler(commandLine)

                // Create the LLDB communicator and attach it as a process listener
                // *before* starting the process handler, so no output is missed.
                val lldb = LldbCommunicator(processHandler)
                lldb.attachToProcessHandler()

                ProcessTerminatedListener.attach(processHandler)
                processHandler.startNotify()

                val console = TextConsoleBuilderFactory.getInstance()
                    .createBuilder(environment.project)
                    .console
                    .also { it.attachToProcess(processHandler) }

                // Disable ASLR so that LLDB does not attempt to
                // disable address-space layout randomisation for the
                // inferior — wasmtime manages its own memory layout
                // and the ASLR setting can cause launch failures on
                // some platforms.
                lldb.sendCommand("settings set target.disable-aslr false")

                // Enable JIT loader so LLDB can see JIT-compiled symbols.
                // Wasmtime uses the GDB JIT interface to register
                // JIT-compiled code on all platforms (macOS, Linux,
                // Windows), so this setting is needed everywhere.
                lldb.sendCommand("settings set plugin.jit-loader.gdb.enable on")

                // Note: we do NOT call lldb.runProcess() here.
                // The platform will first call registerBreakpoint() for every
                // existing breakpoint and then call sessionInitialized().
                // We start the inferior in sessionInitialized() so that all
                // breakpoints are already set in LLDB when wasmtime launches.

                return WasmDebugProcess(
                    session,
                    console,
                    processHandler,
                    lldb,
                    compositionUsed = buildResult.compositionUsed,
                    dwarfInjected = buildResult.dwarfInjected,
                    engine = WasmEngine.WASMTIME,
                    executedWasmPath = buildResult.executedWasmPath,
                ).also {
                    it.dwarfVariableResolver = dwarfResolver
                }
            }
        }

        return startDebugSessionForRunner(environment, starter)
    }

    /**
     * Result holder for the blocking preparatory work that must
     * complete before the WAMR debug session UI is created.
     */
    internal class WamrPrepResult(
        val iwasmHandler: OSProcessHandler,
        val debugInfo: WasmDebugInfoLoad<WasmDwarfVariableResolver>?,
        val debugHost: String,
        val debugPort: Int,
        /** The LLDB that passed the start check. */
        val lldbPath: String,
    )

    /**
     * Result holder for the blocking preparatory work for a Wasmtime
     * gdbstub debug session.
     */
    internal class WasmtimeGdbPrepResult(
        val wasmtimeHandler: OSProcessHandler,
        val debugInfo: WasmDebugInfoLoad<WasmDwarfVariableResolver>?,
        val debugHost: String,
        val debugPort: Int,
        val executedWasmPath: String?,
        /** The LLDB that passed the start check. */
        val lldbPath: String,
        /** Whether Wasmtime said that its debug server listens. */
        val serverAnnounced: Boolean,
    )

    /**
     * Launches a Wasmtime gdbstub debug session.
     *
     * 1. Probes whether the configured wasmtime supports `-g` (gdbstub) and whether LLDB starts.
     * 2. Starts wasmtime with `-g <host>:<port>` in a modal progress task.
     * 3. Waits for "Debugger listening on" in wasmtime output.
     * 4. Starts a plain LLDB and connects via `process connect --plugin wasm`.
     */
    private fun doExecuteWasmtimeGdb(
        configuration: WasmRunConfiguration,
        environment: ExecutionEnvironment,
    ): RunContentDescriptor? {
        val launch = DebugLaunch()
        return launch.guard { startWasmtimeGdbSession(configuration, environment, launch) }
    }

    private fun startWasmtimeGdbSession(
        configuration: WasmRunConfiguration,
        environment: ExecutionEnvironment,
        launch: DebugLaunch,
    ): RunContentDescriptor? {
        offerWasiSdkIfAbsent(environment.project, configuration)
        val prep = ProgressManager.getInstance()
            .runProcessWithProgressSynchronously(
                ThrowableComputable { prepareWasmtimeGdbSession(configuration, environment, launch) },
                "Starting Wasmtime debug server…",
                true,
                environment.project,
            )

        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                val lldbCommandLine = GeneralCommandLine().apply {
                    exePath = prep.lldbPath
                    withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
                }

                LOG.info("Starting LLDB for Wasmtime gdbstub connection: ${prep.lldbPath}")

                val lldbHandler = MostlySilentOSProcessHandler(lldbCommandLine)
                launch.own("LLDB") { lldbHandler.endProcess() }
                val lldb = LldbCommunicator(lldbHandler)
                lldb.attachToProcessHandler()

                ProcessTerminatedListener.attach(lldbHandler)
                lldbHandler.startNotify()

                // Disable ASLR so LLDB does not try to disable address-space
                // layout randomisation for the inferior.
                lldb.sendCommand("settings set target.disable-aslr false")

                val console = TextConsoleBuilderFactory.getInstance()
                    .createBuilder(environment.project)
                    .console
                    .also { it.attachToProcess(lldbHandler) }

                // Under gdbstub the guest's stdio stays on the wasmtime process
                // (unlike the old direct-LLDB flow where wasmtime was the LLDB
                // inferior); mirror it into the session stream so the Debug
                // console still shows the program output.
                prep.wasmtimeHandler.addProcessListener(object : ProcessAdapter() {
                    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                        lldbHandler.notifyTextAvailable(event.text ?: return, outputType)
                    }
                })

                return WasmtimeGdbDebugProcess(
                    session,
                    console,
                    lldbHandler,
                    prep.wasmtimeHandler,
                    lldb,
                    debugHost = prep.debugHost,
                    debugPort = prep.debugPort,
                    executedWasmPath = prep.executedWasmPath,
                    captureGdbstubAddress = configuration.gdbstubCaptureAddress,
                    lldbPath = prep.lldbPath,
                    serverAnnounced = prep.serverAnnounced,
                    limits = limits ?: DebugStartLimits.WASMTIME,
                ).also {
                    it.useDebugInfo(prep.debugInfo, configuration, environment.project)
                }
            }
        }

        return startDebugSessionForRunner(environment, starter)
    }

    /**
     * Performs all blocking preparatory work for a Wasmtime gdbstub debug
     * session: probes gdbstub capability and LLDB, picks a free port, launches
     * wasmtime with `-g <host>:<port>`, and waits for the readiness line.
     * Intended to run inside a modal progress task. [launch] owns wasmtime.
     */
    internal fun prepareWasmtimeGdbSession(
        configuration: WasmRunConfiguration,
        environment: ExecutionEnvironment,
        launch: DebugLaunch = DebugLaunch(),
    ): WasmtimeGdbPrepResult {
        val wasmtimePath = configuration.wasmtimePath.ifBlank {
            WasmRuntimeSettings.getInstance().effectiveWasmtimePath()
        }

        // Probe whether this wasmtime version supports the gdbstub flag.
        probeWasmtimeGdbSupport(wasmtimePath, configuration.workingDirectory)
        val lldbPath = checkedLldbPath(environment.project, resolveLldb(configuration))

        // Pick a free ephemeral port the same way WAMR does.
        val debugHost = WamrDebugCommandLineState.DEFAULT_DEBUG_HOST
        val debugPort = allocateFreePort()

        val buildResult = WasmtimeDebugCommandLineState.buildWasmtimeArguments(configuration, environment)

        val wasmtimeArgs = buildWasmtimeGdbArgs(
            input = WasmRunInput(
                wasmFilePath = configuration.wasmFilePath,
                wasmBuffer = buildResult.executedWasmPath?.let { java.io.File(it).toCommonByteBuffer() }
                    ?: java.io.File(configuration.wasmFilePath).toCommonByteBuffer(),
                programArguments = configuration.programArguments,
                workingDirectory = configuration.workingDirectory,
                runtimeOptions = configuration.wasmtimeOptions,
                effectiveWasmPath = buildResult.executedWasmPath,
            ),
            port = debugPort,
            host = debugHost,
        )

        val wasmtimeCommandLine = GeneralCommandLine().apply {
            exePath = wasmtimePath
            addParameters(wasmtimeArgs.arguments)
            val workDir = wasmtimeArgs.workingDirectory ?: configuration.workingDirectory.ifBlank { null }
            if (workDir != null) withWorkDirectory(workDir)
            withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
        }

        LOG.info("Starting Wasmtime gdbstub: ${wasmtimeCommandLine.commandLineString}")

        val wasmtimeHandler = MostlySilentOSProcessHandler(wasmtimeCommandLine)
        launch.own("Wasmtime") { wasmtimeHandler.endProcess() }
        ProcessTerminatedListener.attach(wasmtimeHandler)

        // Wait for wasmtime to print "Debugger listening on 127.0.0.1:<port>".
        val readyLatch = CountDownLatch(1)
        val wasmtimeOutput = Collections.synchronizedList(mutableListOf<String>())
        wasmtimeHandler.addProcessListener(object : ProcessAdapter() {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                val text = event.text ?: return
                wasmtimeOutput.add(text)
                if (text.contains(WasmtimeGdbDebugProcess.READY_MARKER)) {
                    readyLatch.countDown()
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                readyLatch.countDown()
            }
        })
        wasmtimeHandler.startNotify()

        val readyWaitMs = (limits ?: DebugStartLimits.WASMTIME).readyWaitMs
        val ready = readyLatch.awaitOrCancel(readyWaitMs)
        if (!ready) {
            LOG.warn("Timed out waiting for Wasmtime gdbstub readiness (${readyWaitMs}ms). Proceeding anyway.")
        }
        if (wasmtimeHandler.isProcessTerminated) {
            val output = wasmtimeOutput.joinToString("").trim()
            val exitCode = wasmtimeHandler.exitCode
            throw ExecutionException(
                "Wasmtime terminated before the debug server started (exit code $exitCode)." +
                    if (output.isNotEmpty()) "\n\nwasmtime output:\n$output" else ""
            )
        }

        return WasmtimeGdbPrepResult(
            wasmtimeHandler = wasmtimeHandler,
            debugInfo = loadDebugInfo(configuration),
            debugHost = debugHost,
            debugPort = debugPort,
            executedWasmPath = buildResult.executedWasmPath,
            lldbPath = lldbPath,
            // The end of the process also ends the wait, but that is an error above.
            serverAnnounced = ready,
        )
    }

    private fun doExecuteWamr(
        configuration: WasmRunConfiguration,
        environment: ExecutionEnvironment,
    ): RunContentDescriptor? {
        val launch = DebugLaunch()
        return launch.guard { startWamrSession(configuration, environment, launch) }
    }

    private fun startWamrSession(
        configuration: WasmRunConfiguration,
        environment: ExecutionEnvironment,
        launch: DebugLaunch,
    ): RunContentDescriptor? {
        offerWasiSdkIfAbsent(environment.project, configuration)
        // All blocking preparatory work (iwasm launch, server
        // readiness wait, DWARF parsing) runs inside a modal
        // progress task. The modal dialog pumps UI events so the
        // IDE stays responsive while we wait.
        val prep = ProgressManager.getInstance()
            .runProcessWithProgressSynchronously(
                ThrowableComputable { prepareWamrSession(configuration, launch) },
                "Starting WAMR debug server\u2026",
                true,
                environment.project,
            )

        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                // Step 2: Start LLDB (no inferior — we'll connect remotely)
                val lldbCommandLine = GeneralCommandLine().apply {
                    exePath = prep.lldbPath
                    withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
                }

                LOG.info("Starting LLDB for WAMR remote connection")

                val lldbHandler = OSProcessHandler(lldbCommandLine)
                launch.own("LLDB") { lldbHandler.endProcess() }

                val lldb = LldbCommunicator(lldbHandler)
                lldb.attachToProcessHandler()

                ProcessTerminatedListener.attach(lldbHandler)
                lldbHandler.startNotify()

                // Disable ASLR so that LLDB does not attempt to
                // disable address-space layout randomisation for the
                // inferior.
                lldb.sendCommand("settings set target.disable-aslr false")

                val console = TextConsoleBuilderFactory.getInstance()
                    .createBuilder(environment.project)
                    .console
                    .also { it.attachToProcess(lldbHandler) }

                return WamrDebugProcess(
                    session,
                    console,
                    lldbHandler,
                    prep.iwasmHandler,
                    lldb,
                    debugHost = prep.debugHost,
                    debugPort = prep.debugPort,
                    executedWasmPath = configuration.wasmFilePath.takeIf { it.isNotBlank() },
                    engine = WasmEngine.WAMR,
                    lldbPath = prep.lldbPath,
                    limits = limits ?: DebugStartLimits.WAMR,
                ).also {
                    it.useDebugInfo(prep.debugInfo, configuration, environment.project)
                }
            }
        }

        return startDebugSessionForRunner(environment, starter)
    }

    /**
     * Performs all blocking preparatory work for a WAMR debug
     * session: checks LLDB, launches iwasm, waits for the debug server to
     * become ready, and pre-parses DWARF metadata. This method
     * is intended to run inside a modal progress task so the
     * EDT stays responsive. [launch] owns iwasm.
     */
    internal fun prepareWamrSession(
        configuration: WasmRunConfiguration,
        launch: DebugLaunch = DebugLaunch(),
    ): WamrPrepResult {
        val debugHost = WamrDebugCommandLineState.DEFAULT_DEBUG_HOST
        val debugPort = allocateFreePort()
        val iwasmPath = configuration.wamrPath.ifBlank {
            WasmRuntimeSettings.getInstance().effectiveWamrPath()
        }
        // Before the arguments are built, so that a rejected start writes no import stubs.
        // With stubs iwasm starts in their temp directory, where a relative path cannot
        // name it anyway, so the configured working directory is the one to probe in.
        probeWamrDebugSupport(iwasmPath, configuration.workingDirectory)
        val lldbPath = checkedLldbPath(configuration.project, resolveLldb(configuration))
        val buildResult = WamrDebugCommandLineState.buildWamrArguments(configuration, debugHost, debugPort)

        // Step 1: Start iwasm with debug server
        val iwasmCommandLine = GeneralCommandLine().apply {
            exePath = iwasmPath
            addParameters(buildResult.arguments)

            // When stub modules were generated, use the stub
            // directory as the working directory so WAMR can
            // find the <module_name>.wasm files.
            val workDir = buildResult.stubDir?.absolutePath
                ?: configuration.workingDirectory.ifBlank { null }
            if (workDir != null) {
                withWorkDirectory(workDir)
            }
            withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
        }

        LOG.info("Starting WAMR debug server: ${iwasmCommandLine.commandLineString}")

        val iwasmHandler = OSProcessHandler(iwasmCommandLine)
        launch.own("WAMR") { iwasmHandler.endProcess() }
        ProcessTerminatedListener.attach(iwasmHandler)

        // Wait for the WAMR debug server to start listening
        // before launching LLDB. iwasm prints a line like
        //   "Debug server listening on 127.0.0.1:1234"
        // when the GDB remote stub is ready for connections.
        // We also collect all output so that if iwasm exits
        // early we can include the actual error in the message.
        val serverReadyLatch = CountDownLatch(1)
        val iwasmOutput = Collections.synchronizedList(mutableListOf<String>())
        iwasmHandler.addProcessListener(object : ProcessAdapter() {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                val text = event.text ?: return
                iwasmOutput.add(text)
                if (text.contains("Debug server listening on") ||
                    text.contains("debug server listening on")) {
                    serverReadyLatch.countDown()
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                // Unblock the latch if iwasm exits before we see
                // the listening message (e.g. bad arguments).
                serverReadyLatch.countDown()
            }
        })
        iwasmHandler.startNotify()

        val readyWaitMs = (limits ?: DebugStartLimits.WAMR).readyWaitMs
        val serverReady = serverReadyLatch.awaitOrCancel(readyWaitMs)
        if (!serverReady) {
            LOG.warn(
                "Timed out waiting for WAMR debug server to start " +
                    "listening (${readyWaitMs}ms). " +
                    "Proceeding with LLDB connection anyway."
            )
        }
        if (iwasmHandler.isProcessTerminated) {
            val output = iwasmOutput.joinToString("").trim()
            val exitCode = iwasmHandler.exitCode
            val details = if (looksLikeWamrDebugNotSupported(output)) {
                wamrWithoutDebugServerMessage(iwasmPath)
            } else {
                buildString {
                    append("WAMR (iwasm) process terminated before debug ")
                    append("server started (exit code $exitCode).")
                    if (output.isNotEmpty()) {
                        append("\n\niwasm output:\n")
                        append(output)
                    }
                    append("\n\nCommand: ${iwasmCommandLine.commandLineString}")
                    append("\n\nPossible causes:")
                    append("\n  - iwasm was not built with debug ")
                    append("support (-DWAMR_BUILD_DEBUG_INTERP=1)")
                    append("\n  - The Wasm module path is incorrect ")
                    append("or the module has missing imports")
                    append("\n  - The debug port is already in use")
                }
            }
            LOG.warn(details)
            throw ExecutionException(details)
        }

        return WamrPrepResult(
            iwasmHandler = iwasmHandler,
            debugInfo = loadDebugInfo(configuration),
            debugHost = buildResult.debugHost,
            debugPort = buildResult.debugPort,
            lldbPath = lldbPath,
        )
    }

    /** Null if there is no module file to read. */
    private fun loadDebugInfo(configuration: WasmRunConfiguration): WasmDebugInfoLoad<WasmDwarfVariableResolver>? {
        val bytes = try {
            File(configuration.wasmFilePath).takeIf { it.exists() }?.readBytes()
        } catch (e: IOException) {
            LOG.warn("Failed to read ${configuration.wasmFilePath} for its debug info", e)
            null
        } ?: return null
        return WasmDwarfVariableResolver.load(bytes, ProgressManager::checkCanceled)
    }

    private fun WasmDebugProcess.useDebugInfo(
        debugInfo: WasmDebugInfoLoad<WasmDwarfVariableResolver>?,
        configuration: WasmRunConfiguration,
        project: Project,
    ) {
        if (debugInfo == null) return
        useDebugInfo(debugInfo, DebugInfoNotice(project, File(configuration.wasmFilePath).name, DebugInfoNotice.Kind.LLDB))
    }

    companion object {
        private val LOG = Logger.getInstance(WasmDebugRunner::class.java)
        const val RUNNER_ID = "WasmDebugRunner"

        private const val PROBE_TIMEOUT_MS = 10_000

        /**
         * Text fragment wasmtime includes in the `--help` output for the
         * gdbstub flag. Used by [probeWasmtimeGdbSupport] to detect support.
         */
        internal const val WASMTIME_GDB_HELP_MARKER = "--gdbstub"

        /**
         * The usage line of `wasmtime run --help`. Tells the help text apart from the
         * output of a wasmtime that fails. Any program name is accepted, because
         * wasmtime prints the name it was started under.
         */
        private val WASMTIME_RUN_USAGE_LINE = Regex("""^Usage: .+ run \[OPTIONS]""", RegexOption.MULTILINE)

        /** Default LLDB executable name, resolved via PATH. Replaced in tests: most computers have an `lldb`. */
        internal var DEFAULT_LLDB_PATH = if (SystemInfo.isWindows) "lldb.exe" else "lldb"

        /** What [findDefaultLldb] asks. Replaced in tests, so that they do not depend on the LLDB of the computer. */
        internal var defaultLldbLookup: () -> String? = {
            val lldb = resolveDefaultLldbPath()
            if (lldb.contains('/') || lldb.contains('\\')) lldb else PathEnvironmentVariableUtil.findInPath(lldb)?.absolutePath
        }

        /** The full path of the LLDB found on this computer, or `null` if there is none. */
        internal fun findDefaultLldb(): String? = defaultLldbLookup()

        /**
         * The LLDB for [configuration] and the reason.
         *
         * WAMR debugging requires LLDB 22+ which includes the Wasm process plugin. On macOS the
         * system LLDB (Apple's build) does not include this plugin, so users need the LLDB of a
         * wasi-sdk or a standalone LLVM/LLDB build (e.g. via Homebrew).
         */
        internal fun resolveLldb(configuration: WasmRunConfiguration): ResolvedLldb =
            WasmRuntimeSettings.getInstance().resolveLldb(configuration.lldbPath)

        /**
         * The path of [lldb] if it starts, see [findLldbStartProblem]. Otherwise throws an [ExecutionException]
         * whose message is notification content. Blocks; not for the EDT.
         */
        internal fun checkedLldbPath(project: Project, lldb: ResolvedLldb): String {
            val problem = findLldbStartProblem(lldb.path) ?: return lldb.path
            // A download helps only if no path is set: a set path wins over the wasi-sdk.
            if (lldb.source == LldbSource.NOT_FOUND) WasiSdkOffer.showLldbMissingNotification(project)
            val settings = WasmRuntimeSettings.getInstance()
            val afterClearing = when (lldb.source) {
                LldbSource.RUN_CONFIGURATION -> settings.resolveLldb()
                LldbSource.SETTINGS -> settings.resolveLldbWithoutSettingsPath()
                LldbSource.WASI_SDK, LldbSource.DEFAULT, LldbSource.NOT_FOUND -> null
            }
            throw ExecutionException(toNotificationContent(problem.describe(lldb, afterClearing)))
        }

        internal const val DISABLE_EXTERNAL_SYMBOL_LOOKUP_COMMAND =
            "settings set symbols.enable-external-lookup false"

        internal fun buildWasmtimeLldbParameters(
            wasmtimePath: String,
            wasmtimeArguments: List<String>,
            disableExternalSymbolLookup: Boolean = shouldDisableExternalSymbolLookup(),
        ): List<String> = buildList {
            if (disableExternalSymbolLookup) {
                // This must run before LLDB creates the Wasmtime target. Some Linux
                // and Windows LLDB distributions can block indefinitely in external symbol
                // locators during target creation. Wasmtime's JIT symbols are loaded
                // later through the GDB JIT interface and are unaffected.
                add("-O")
                add(DISABLE_EXTERNAL_SYMBOL_LOOKUP_COMMAND)
            }
            add("--")
            add(wasmtimePath)
            addAll(wasmtimeArguments)
        }

        internal fun shouldDisableExternalSymbolLookup(
            isLinux: Boolean = SystemInfo.isLinux,
            isWindows: Boolean = SystemInfo.isWindows,
        ): Boolean = isLinux || isWindows

        /**
         * Resolves the default LLDB executable path by checking
         * well-known installation locations before falling back
         * to a bare command name for PATH lookup.
         *
         * Resolution order:
         * 1. Homebrew standalone LLDB, then legacy LLVM installations on macOS
         * 2. Versioned LLVM packages on Linux
         * 3. Bare `lldb` / `lldb.exe` for PATH lookup
         */
        fun resolveDefaultLldbPath(): String {
            if (!SystemInfo.isWindows) {
                val candidates = mutableListOf<String>()
                if (SystemInfo.isMac) {
                    return resolveMacOsLldbPath { File(it).exists() }
                } else {
                    // Linux: discover versioned LLVM packages by listing
                    // directories rather than hardcoding version numbers.
                    val versionedBins = discoverVersionedFiles(File("/usr/bin"), "lldb-")
                    for (path in versionedBins) {
                        candidates.add(path)
                    }
                    val llvmDirs = discoverVersionedFiles(File("/usr/lib"), "llvm-")
                    for (path in llvmDirs) {
                        candidates.add(path + "/bin/lldb")
                    }
                    // Unversioned fallbacks
                    candidates.add("/usr/bin/lldb")
                    candidates.add("/usr/lib/llvm/bin/lldb")
                }
                for (candidate in candidates) {
                    if (File(candidate).exists()) return candidate
                }
            }
            return DEFAULT_LLDB_PATH
        }

        internal fun resolveMacOsLldbPath(exists: (String) -> Boolean): String =
            listOf(
                "/opt/homebrew/opt/lldb/bin/lldb",
                "/usr/local/opt/lldb/bin/lldb",
                "/opt/homebrew/opt/llvm/bin/lldb",
                "/usr/local/opt/llvm/bin/lldb",
                "/usr/bin/lldb",
            ).firstOrNull(exists) ?: "lldb"

        /**
         * Lists entries in [directory] whose names start with [prefix],
         * extracts the numeric version suffix, and returns their full
         * paths sorted by version descending (newest first).
         */
        internal fun discoverVersionedFiles(directory: File, prefix: String): List<String> {
            val entries = directory.listFiles() ?: return emptyList()
            return entries
                .filter { it.name.startsWith(prefix) }
                .mapNotNull { file ->
                    val suffix = file.name.removePrefix(prefix)
                    val version = suffix.toIntOrNull() ?: return@mapNotNull null
                    version to file.absolutePath
                }
                .sortedByDescending { it.first }
                .map { it.second }
        }

        /** Whether [lldbExe] is a path to no file, or a bare command name absent from PATH. */
        internal fun isLldbCommandMissing(lldbExe: String): Boolean =
            if (lldbExe.contains('/') || lldbExe.contains('\\')) {
                !File(lldbExe).exists()
            } else {
                PathEnvironmentVariableUtil.findInPath(lldbExe) == null
            }

        /** Set once the wasi-sdk install offer was shown; resets with the IDE. */
        @Volatile
        private var wasiSdkOfferShown = false

        /**
         * Offers the wasi-sdk download once per IDE session when a wasm debug
         * session starts with no managed wasi-sdk installed and no explicit
         * LLDB path configured (per run configuration or in settings). Skipped
         * when LLDB cannot be found at all, because [checkedLldbPath]
         * already shows the actionable warning for that case. Checks run on a
         * pooled thread; the debug session is never blocked.
         */
        internal fun offerWasiSdkIfAbsent(project: Project, configuration: WasmRunConfiguration) {
            if (wasiSdkOfferShown) return
            if (configuration.lldbPath.isNotBlank()) return
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
                if (wasiSdkOfferShown) return@executeOnPooledThread
                val settings = WasmRuntimeSettings.getInstance()
                if (!settings.state.lldbPath.isNullOrBlank()) return@executeOnPooledThread
                if (isLldbCommandMissing(resolveDefaultLldbPath())) return@executeOnPooledThread
                if (org.jetbrains.hexana.wasisdk.WasiSdkStorage.getInstance().installedVersions().isNotEmpty()) {
                    return@executeOnPooledThread
                }
                wasiSdkOfferShown = true
                WasiSdkOffer.showWasiSdkAbsentNotification(project)
            }
        }

        /**
         * Probes whether the wasmtime at [wasmtimePath] supports the
         * gdbstub flag by running `wasmtime run --help` on a background
         * thread and checking for [WASMTIME_GDB_HELP_MARKER] in the output.
         *
         * Throws [ExecutionException] with a clear message when the help text
         * has no such flag, so the session fails early rather than hanging with
         * no useful feedback. Any other output says nothing about the flag.
         */
        internal fun probeWasmtimeGdbSupport(wasmtimePath: String, workingDirectory: String = "") {
            // Probe failed (e.g. wasmtime not on PATH): proceed, the actual
            // launch will fail with a more informative OS error.
            val helpOutput = readOutput(workingDirectory, wasmtimePath, "run", "--help") ?: return
            val isRunHelp = WASMTIME_RUN_USAGE_LINE.containsMatchIn(helpOutput)

            if (isRunHelp && !helpOutput.contains(WASMTIME_GDB_HELP_MARKER)) {
                // The version helps to tell an old wasmtime from a build
                // without the `gdbstub` cargo feature.
                val version = readOutput(workingDirectory, wasmtimePath, "--version")?.trim()
                val versionSuffix = if (version.isNullOrBlank()) "" else " ($version)"
                throw ExecutionException(
                    "This wasmtime build has no debug server (-g): ${displayedPath(wasmtimePath)}$versionSuffix. " +
                        "Use an official release binary from https://github.com/bytecodealliance/wasmtime/releases. " +
                        "Versions below 44 are too old."
                )
            }
        }

        /**
         * Probes whether the iwasm at [iwasmPath] was built with a debug
         * server, by reading the option list of `iwasm --help`. Throws
         * [ExecutionException] when it was not. Does nothing when the help
         * text cannot be obtained.
         */
        internal fun probeWamrDebugSupport(iwasmPath: String, workingDirectory: String = "") {
            val helpOutput = readOutput(workingDirectory, iwasmPath, "--help") ?: return
            if (looksLikeWamrDebugNotSupported(helpOutput)) {
                throw ExecutionException(wamrWithoutDebugServerMessage(iwasmPath))
            }
        }

        private fun wamrWithoutDebugServerMessage(iwasmPath: String): String =
            "This iwasm build has no debug server (-g): ${displayedPath(iwasmPath)}. " +
                "Use an iwasm built with WAMR_BUILD_DEBUG_INTERP=1."

        /** A bare command name with the file it stands for on PATH; anything else unchanged. */
        internal fun displayedPath(executable: String, findInPath: (String) -> String? = ::findInPath): String =
            if (executable.contains('/') || executable.contains('\\')) executable else findInPath(executable) ?: executable

        /** The full path of the file that [command] stands for on PATH, or `null`. Reads the folders of PATH; not for the EDT. */
        internal fun findInPath(command: String): String? = PathEnvironmentVariableUtil.findInPath(command)?.absolutePath

        /** Stdout and stderr of a short probe command, or `null` when it cannot be run. */
        private fun readOutput(workingDirectory: String, executable: String, vararg parameters: String): String? = try {
            val commandLine = GeneralCommandLine(executable, *parameters)
                .withWorkDirectory(workingDirectory.ifBlank { null })
            val output = CapturingProcessHandler(commandLine).runProcess(PROBE_TIMEOUT_MS)
            if (output.isTimeout) null else output.stdout + output.stderr
        } catch (e: ExecutionException) {
            LOG.warn("Could not run $executable ${parameters.joinToString(" ")}: ${e.message}")
            null
        }

        /**
         * Allocates a free ephemeral TCP port by briefly binding [ServerSocket]
         * to port 0 and reading back the OS-assigned port number.
         */
        internal fun allocateFreePort(): Int =
            ServerSocket(0).use { it.localPort }
    }
}

/**
 * Process handler for long-lived, mostly silent debug processes
 * (the wasmtime gdbstub waiting for a debugger, the interactive
 * LLDB). Uses the blocking reader the platform recommends to avoid
 * "Process hasn't generated any output for a long time" warnings
 * and the busy-poll CPU cost behind them.
 */
internal class MostlySilentOSProcessHandler(
    commandLine: GeneralCommandLine,
) : OSProcessHandler(commandLine) {
    override fun readerOptions(): BaseOutputReader.Options =
        BaseOutputReader.Options.forMostlySilentProcess()
}
