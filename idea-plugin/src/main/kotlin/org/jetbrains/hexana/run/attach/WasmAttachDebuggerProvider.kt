package org.jetbrains.hexana.run.attach

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessInfo
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.execution.ParametersListUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.attach.LocalAttachHost
import com.intellij.xdebugger.attach.XAttachDebugger
import com.intellij.xdebugger.attach.XAttachDebuggerProvider
import com.intellij.xdebugger.attach.XAttachHost
import org.jetbrains.hexana.run.CdpDebugInfo
import org.jetbrains.hexana.run.CdpDebugProcess
import org.jetbrains.hexana.run.CdpDebugRunner
import org.jetbrains.hexana.run.DebugInfoNotice
import org.jetbrains.hexana.run.DebugLaunch
import org.jetbrains.hexana.run.LldbCommunicator
import org.jetbrains.hexana.run.MostlySilentOSProcessHandler
import org.jetbrains.hexana.run.WamrDebugProcess
import org.jetbrains.hexana.run.WasmDebugRunner
import org.jetbrains.hexana.run.WasmDwarfVariableResolver
import org.jetbrains.hexana.run.WasmEngine
import org.jetbrains.hexana.run.WasmRuntimeSettings
import org.jetbrains.hexana.run.WasmtimeGdbDebugProcess
import org.jetbrains.hexana.run.endProcess
import org.jetbrains.hexana.run.startAttachedDebugSession
import org.jetbrains.hexana.run.withWriteIntentOnEdt
import org.jetbrains.hexana.shared.CdpPageTarget
import org.jetbrains.hexana.shared.ListeningEndpoint
import org.jetbrains.hexana.shared.WasmDebugInfoLoad
import org.jetbrains.hexana.shared.windowsArgumentsAfterExecutable
import org.jetbrains.hexana.shared.WasmAttachRuntime
import org.jetbrains.hexana.shared.WasmAttachTarget
import org.jetbrains.hexana.shared.detectWasmAttachTarget
import org.jetbrains.hexana.shared.gdbStubEndpoint
import java.io.File
import javax.swing.JList

/**
 * Contributes Hexana's Wasm debuggers to **Run | Attach to Process…** for
 * local processes that already serve a debug endpoint:
 *
 * - `wasmtime run -g <host>:<port>` and `iwasm -g=<host>:<port>`: LLDB
 *   connects to the runtime's gdbstub, as in a launched session.
 * - `node --inspect[-brk|-wait]` and Chromium browsers started with
 *   `--remote-debugging-port`: Hexana's CDP debugger connects to the
 *   inspector.
 *
 * Ending an attached session detaches; the process keeps running.
 */
class WasmAttachDebuggerProvider : XAttachDebuggerProvider {

    override fun isAttachHostApplicable(attachHost: XAttachHost): Boolean = attachHost is LocalAttachHost

    override fun getAvailableDebuggers(
        project: Project,
        attachHost: XAttachHost,
        processInfo: ProcessInfo,
        contextHolder: UserDataHolder,
    ): List<XAttachDebugger> {
        val target = detectWasmAttachTarget(processInfo) ?: return emptyList()
        if (target is WasmAttachTarget.GdbStub && isGdbStubInUse(project, target)) return emptyList()
        // Hexana's own debug launches (`node --inspect-brk=0`, Chrome with
        // `--remote-debugging-port=0`) are direct children of the IDE and
        // already have a session.
        if (target.needsPortDiscovery && processInfo.parentPid.toLong() == ProcessHandle.current().pid()) {
            return emptyList()
        }
        return listOf(WasmAttachDebugger(target))
    }

    /** A gdbstub serves one debugger; hide endpoints a running session already holds. */
    private fun isGdbStubInUse(project: Project, target: WasmAttachTarget.GdbStub): Boolean {
        val endpoint = target.gdbStubEndpoint
        return XDebuggerManager.getInstance(project).debugSessions.any { session ->
            when (val process = session.debugProcess) {
                is WasmtimeGdbDebugProcess -> process.debugEndpoint == endpoint
                is WamrDebugProcess -> process.debugEndpoint == endpoint
                else -> false
            }
        }
    }
}

internal fun detectWasmAttachTarget(processInfo: ProcessInfo): WasmAttachTarget? {
    val args = exactArguments(processInfo.pid) ?: try {
        // Windows: the platform leaves `args` empty unless the command line
        // starts with the image name, so `node --inspect app.js` typed in
        // cmd.exe (and every npm script) would go unnoticed. The full command
        // line is split with Windows (backslash-literal) rules instead.
        if (SystemInfo.isWindows) {
            windowsArgumentsAfterExecutable(processInfo.commandLine, processInfo.executableName)
        } else {
            ParametersListUtil.parse(processInfo.args)
        }
    } catch (_: Exception) {
        return null
    }
    return detectWasmAttachTarget(processInfo.executableName, args)
}

/**
 * The exact argument list (without argv[0]) where the OS exposes it:
 * `/proc/<pid>/cmdline` on Linux, NUL-separated. Elsewhere null, and the
 * joined command line from the process list is tokenized instead.
 */
private fun exactArguments(pid: Int): List<String>? {
    if (!SystemInfo.isLinux) return null
    return try {
        val raw = File("/proc/$pid/cmdline").readText()
        raw.split('\u0000').dropLastWhile { it.isEmpty() }.drop(1)
    } catch (_: Exception) {
        null
    }
}

private class WasmAttachDebugger(private val target: WasmAttachTarget) : XAttachDebugger {

    override fun getDebuggerDisplayName(): String = "Hexana WebAssembly (${describe(target)})"

    private fun describe(target: WasmAttachTarget): String {
        val port = (target as? WasmAttachTarget.GdbStub)?.port
            ?: (target as? WasmAttachTarget.NodeInspector)?.port
            ?: (target as WasmAttachTarget.ChromeDevTools).port
        val host = (target as? WasmAttachTarget.GdbStub)?.host ?: (target as? WasmAttachTarget.NodeInspector)?.host
        val where = when {
            port == 0 -> "port chosen at startup"
            host != null -> "$host:$port"
            else -> "port $port"
        }
        return when (target.runtime) {
            WasmAttachRuntime.WASMTIME -> "Wasmtime gdbstub $where"
            WasmAttachRuntime.WAMR -> "WAMR gdbstub $where"
            WasmAttachRuntime.NODE_JS -> "Node.js inspector $where"
            WasmAttachRuntime.BROWSER -> "Chrome DevTools $where"
        }
    }

    /**
     * The attach dialog reports only [ExecutionException]s (as an error
     * balloon); any other exception escapes it, leaving the dialog open with
     * nothing shown. So everything else is wrapped, and a cancelled progress
     * ends the attach quietly.
     */
    override fun attachDebugSession(project: Project, attachHost: XAttachHost, processInfo: ProcessInfo) {
        try {
            doAttach(project, processInfo)
        } catch (e: ExecutionException) {
            throw e
        } catch (e: ProcessCanceledException) {
            LOG.info("Attach to ${processInfo.pid} cancelled")
        } catch (e: Exception) {
            LOG.warn("Attach to ${processInfo.pid} failed", e)
            throw ExecutionException(e.message ?: e.javaClass.simpleName, e)
        }
    }

    private fun doAttach(project: Project, processInfo: ProcessInfo) {
        val sessionName = "${processInfo.executableDisplayName} (${processInfo.pid})"
        val prepared = runBlockingWork(project, "Attaching to ${processInfo.executableDisplayName}…") {
            prepareStarter(project, processInfo)
        }
        runOnEdt {
            when (prepared) {
                is Prepared.Ready -> prepared.launch.guard { startAttachedDebugSession(project, sessionName, prepared.starter) }
                is Prepared.ChoosePage -> choosePage(project, prepared.pages) { page ->
                    // Runs after the attach dialog returned, so report failures here.
                    try {
                        startAttachedDebugSession(project, "$sessionName: ${page.label}", prepared.starterFor(page))
                    } catch (e: Exception) {
                        LOG.warn("Attach to ${processInfo.pid} (${page.url}) failed", e)
                        ExecutionUtil.handleExecutionError(project, ToolWindowId.DEBUG, "Attach to ${page.label}", e)
                    }
                }
            }
        }
    }

    /** What attaching needs after the blocking preparation: a starter, or the user's tab choice first. */
    private sealed class Prepared {
        /** [launch] owns what the starter creates, but not the target: that belongs to whoever started it. */
        class Ready(val starter: XDebugProcessStarter, val launch: DebugLaunch = DebugLaunch()) : Prepared()
        class ChoosePage(
            val pages: List<CdpPageTarget>,
            val starterFor: (CdpPageTarget) -> XDebugProcessStarter,
        ) : Prepared()
    }

    /** A popup listing the browser's tabs (title, then URL); [onChosen] runs on the EDT. */
    private fun choosePage(project: Project, pages: List<CdpPageTarget>, onChosen: (CdpPageTarget) -> Unit) {
        JBPopupFactory.getInstance()
            .createPopupChooserBuilder(pages)
            .setTitle("Choose the Tab to Debug")
            .setRenderer(object : ColoredListCellRenderer<CdpPageTarget>() {
                override fun customizeCellRenderer(
                    list: JList<out CdpPageTarget>,
                    value: CdpPageTarget,
                    index: Int,
                    selected: Boolean,
                    hasFocus: Boolean,
                ) {
                    append(value.label)
                    if (value.title.isNotBlank() && value.url.isNotBlank()) {
                        append("  ${value.url}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            })
            .setNamerForFiltering { "${it.title} ${it.url}" }
            .setItemChosenCallback { page -> onChosen(page) }
            .createPopup()
            .showCenteredInCurrentWindow(project)
    }

    private fun prepareStarter(project: Project, processInfo: ProcessInfo): Prepared {
        val wasmPath = resolveModulePath(target.wasmPathCandidates, processInfo.pid, project.basePath)
        val wasmBytes = wasmPath?.let { path ->
            try {
                File(path).readBytes()
            } catch (e: Exception) {
                LOG.debug("Failed to read attached module $path: ${e.message}")
                null
            }
        }
        return when (target) {
            is WasmAttachTarget.GdbStub -> {
                val endpoint = if (target.needsPortDiscovery) gdbStubEndpoint(processInfo.pid) else target
                val debugInfo = wasmBytes?.let { WasmDwarfVariableResolver.load(it, ProgressManager::checkCanceled) }
                val lldbPath = WasmDebugRunner.checkedLldbPath(project, WasmRuntimeSettings.getInstance().resolveLldb())
                val launch = DebugLaunch()
                Prepared.Ready(gdbStubStarter(project, endpoint, wasmPath, debugInfo, lldbPath, launch), launch)
            }
            is WasmAttachTarget.NodeInspector -> {
                val wsUrl = if (target.needsPortDiscovery) {
                    listeningEndpoints(processInfo.pid).firstNotNullOfOrNull { (host, port) ->
                        CdpDebugRunner.discoverNodeWebSocketUrl(host, port)
                    } ?: throw ExecutionException(
                        "No Node.js inspector answered on the ports this process listens on. " +
                            "Another debugger may already be attached."
                    )
                } else {
                    CdpDebugRunner.discoverNodeWebSocketUrl(target.host, target.port)
                        ?: throw ExecutionException(
                            "No Node.js inspector answered at ${target.host}:${target.port}. " +
                                "Another debugger may already be attached."
                        )
                }
                Prepared.Ready(cdpStarter(project, wsUrl, WasmEngine.NODE_JS, wasmPath, CdpDebugInfo.load(wasmBytes)))
            }
            is WasmAttachTarget.ChromeDevTools -> {
                // A discovered endpoint keeps its host: the browser may listen on ::1 only.
                val endpoints = chromeDevToolsPort(target)?.let { listOf("127.0.0.1" to it) }
                    ?: listeningEndpoints(processInfo.pid).map { (host, port) -> host to port }
                val pages = endpoints.firstNotNullOfOrNull { (host, port) ->
                    CdpDebugRunner.listDebuggablePages(port, host).ifEmpty { null }
                } ?: throw ExecutionException(
                    if (endpoints.isEmpty()) {
                        "Cannot find the DevTools port of this browser."
                    } else {
                        "The browser on DevTools port ${endpoints.joinToString { it.second.toString() }} has no page to debug."
                    }
                )
                // Read here, off the EDT: the tab chooser creates its starter on the EDT.
                val debugInfo = CdpDebugInfo.load(wasmBytes)
                val starterFor = { page: CdpPageTarget ->
                    cdpStarter(project, page.webSocketDebuggerUrl, WasmEngine.BROWSER, wasmPath, debugInfo)
                }
                // Several tabs: the user picks the one running the module.
                pages.singleOrNull()?.let { Prepared.Ready(starterFor(it)) } ?: Prepared.ChoosePage(pages, starterFor)
            }
        }
    }

    private fun gdbStubStarter(
        project: Project,
        target: WasmAttachTarget.GdbStub,
        wasmPath: String?,
        debugInfo: WasmDebugInfoLoad<WasmDwarfVariableResolver>?,
        lldbPath: String,
        launch: DebugLaunch,
    ): XDebugProcessStarter = object : XDebugProcessStarter() {
        override fun start(session: XDebugSession): XDebugProcess {
            val lldbCommandLine = GeneralCommandLine().apply {
                exePath = lldbPath
                withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            }
            LOG.info("Starting LLDB to attach to ${target.runtime.id} gdbstub at ${target.host}:${target.port}")

            val lldbHandler = MostlySilentOSProcessHandler(lldbCommandLine)
            launch.own("LLDB") { lldbHandler.endProcess() }
            val lldb = LldbCommunicator(lldbHandler)
            lldb.attachToProcessHandler()
            ProcessTerminatedListener.attach(lldbHandler)
            lldbHandler.startNotify()
            lldb.sendCommand("settings set target.disable-aslr false")

            val console = TextConsoleBuilderFactory.getInstance()
                .createBuilder(project)
                .console
                .also { it.attachToProcess(lldbHandler) }

            // No runtime handler: the runtime belongs to whoever started it,
            // and the debug process detaches from it on stop.
            val process = if (target.runtime == WasmAttachRuntime.WAMR) {
                WamrDebugProcess(
                    session, console, lldbHandler, null, lldb,
                    debugHost = target.host,
                    debugPort = target.port,
                    executedWasmPath = wasmPath,
                    engine = WasmEngine.WAMR,
                    lldbPath = lldbPath,
                )
            } else {
                WasmtimeGdbDebugProcess(
                    session, console, lldbHandler, null, lldb,
                    debugHost = target.host,
                    debugPort = target.port,
                    executedWasmPath = wasmPath,
                    lldbPath = lldbPath,
                )
            }
            if (debugInfo != null) {
                process.useDebugInfo(debugInfo, DebugInfoNotice(project, wasmPath?.let { File(it).name }, DebugInfoNotice.Kind.LLDB))
            }
            return process
        }
    }

    private fun cdpStarter(
        project: Project,
        wsUrl: String,
        engine: WasmEngine,
        wasmPath: String?,
        debugInfo: CdpDebugInfo,
    ): XDebugProcessStarter {
        return object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                val handler = DetachedTargetProcessHandler().also { it.startNotify() }
                val console = TextConsoleBuilderFactory.getInstance()
                    .createBuilder(project)
                    .console
                    .also { it.attachToProcess(handler) }
                // Without a local module the process reads DWARF from the
                // module bytes the target already compiled.
                return CdpDebugProcess(
                    session = session,
                    console = console,
                    processHandler = handler,
                    wsUrl = wsUrl,
                    engine = engine,
                    dwarfVariableResolver = debugInfo.variables?.resolver,
                    sourceLocationResolver = debugInfo.positions?.resolver,
                    httpServer = null,
                    tempUserDataDir = null,
                    wasmFilePath = wasmPath,
                    missing = debugInfo.missing,
                    debugInfoNotice = DebugInfoNotice(project, wasmPath?.let { File(it).name }, DebugInfoNotice.Kind.CDP),
                    debugInfoLoads = debugInfo.loads,
                )
            }
        }
    }

    /**
     * The endpoint of a gdbstub on an OS-chosen port. A stub takes a single
     * client, so it is not probed: the runtime must listen on exactly one port.
     */
    private fun gdbStubEndpoint(pid: Int): WasmAttachTarget.GdbStub {
        val endpoints = listeningEndpoints(pid)
        val endpoint = endpoints.singleOrNull()
            ?: throw ExecutionException(
                if (endpoints.isEmpty()) {
                    "The runtime is not listening on any TCP port yet."
                } else {
                    "The runtime listens on several ports (${endpoints.joinToString { "${it.host}:${it.port}" }}); " +
                        "start it with an explicit gdbstub port."
                }
            )
        return (target as WasmAttachTarget.GdbStub).copy(host = endpoint.host, port = endpoint.port)
    }

    private fun listeningEndpoints(pid: Int): List<ListeningEndpoint> =
        try {
            findListeningEndpoints(pid)
        } catch (e: Exception) {
            throw ExecutionException("Cannot list the ports process $pid listens on: ${e.message}", e)
        }

    private fun chromeDevToolsPort(target: WasmAttachTarget.ChromeDevTools): Int? {
        if (target.port != 0) return target.port
        val userDataDir = target.userDataDir ?: return null
        return try {
            File(userDataDir, "DevToolsActivePort").takeIf { it.isFile }
                ?.useLines { lines -> lines.firstOrNull()?.trim()?.toIntOrNull() }
                ?.takeIf { it in 1..65535 }
        } catch (e: Exception) {
            LOG.debug("Failed to read DevToolsActivePort in $userDataDir: ${e.message}")
            null
        }
    }
}

/**
 * Stands in for a debuggee the IDE did not start. Ending the session only
 * ends this handler; the real process is left alone.
 */
private class DetachedTargetProcessHandler : ProcessHandler() {
    override fun destroyProcessImpl() = notifyProcessTerminated(0)
    override fun detachProcessImpl() = notifyProcessDetached()
    override fun detachIsDefault(): Boolean = true
    override fun getProcessInput() = null
}

/**
 * Resolves the module from its path candidates (longest first, see
 * [WasmAttachTarget.wasmPathCandidates]); the first that exists wins.
 * Relative paths are tried against the process's working directory
 * (readable on Linux only) and then the project directory.
 */
internal fun resolveModulePath(candidates: List<String>, pid: Int, projectBasePath: String?): String? {
    val baseDirs by lazy {
        buildList {
            if (SystemInfo.isLinux) {
                try {
                    add(File("/proc/$pid/cwd").canonicalFile)
                } catch (_: Exception) {
                }
            }
            if (projectBasePath != null) add(File(projectBasePath))
        }
    }
    for (path in candidates) {
        if (path.isBlank()) continue
        val file = File(path)
        val resolved = if (file.isAbsolute) {
            file.takeIf { it.isFile }
        } else {
            baseDirs.map { File(it, path) }.firstOrNull { it.isFile }
        }
        if (resolved != null) return resolved.absolutePath
    }
    return null
}

private fun <T> runBlockingWork(project: Project, title: String, work: () -> T): T =
    if (ApplicationManager.getApplication().isDispatchThread) {
        withWriteIntentOnEdt {
            ProgressManager.getInstance().runProcessWithProgressSynchronously(
                ThrowableComputable<T, ExecutionException> { work() },
                title,
                true,
                project,
            )
        }
    } else {
        work()
    }

private fun runOnEdt(action: () -> Unit) {
    val application = ApplicationManager.getApplication()
    if (application.isDispatchThread) {
        action()
        return
    }
    var failure: Throwable? = null
    application.invokeAndWait {
        try {
            action()
        } catch (e: Throwable) {
            failure = e
        }
    }
    val error = failure
    if (error != null) throw error
}


private val LOG = Logger.getInstance(WasmAttachDebuggerProvider::class.java)
