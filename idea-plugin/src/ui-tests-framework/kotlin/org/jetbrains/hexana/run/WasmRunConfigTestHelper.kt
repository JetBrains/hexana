package org.jetbrains.hexana.run

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.debugger.impl.shared.proxy.XDebugManagerProxy
import com.intellij.ui.components.JBTextField
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.frame.*
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import org.jetbrains.hexana.toCommonByteBuffer
import java.awt.Component
import java.awt.Container

object WasmRunConfigTestHelper {

    /**
     * Sets a breakpoint in [sourceFileName] at [breakpointLine], launches
     * a debug session for [wasmFileName], waits for the breakpoint to be
     * hit, collects local variable names and values from the top stack
     * frame, resumes execution, and returns the result as a string.
     *
     * The returned string has the format:
     * ```
     * PAUSED
     * name1=value1
     * name2=value2
     * RESUMED
     * ```
     *
     * If the breakpoint is never hit within the timeout, the string
     * starts with `TIMEOUT` instead.
     */
    @JvmStatic
    fun debugWithBreakpointAndInspectVariables(
        project: Project,
        wasmFileName: String,
        sourceFileName: String,
        breakpointLine: Int,
        engine: String,
        wasmtimeOptions: String,
        exportName: String,
        programArgs: String,
        wasmtimePath: String = "",
    ): String {
        removeAllBreakpoints(project)

        val basePath = project.basePath ?: error("project basePath is null")

        // Set breakpoint on the source file
        val sourceFilePath = "$basePath/$sourceFileName"
        val sourceVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(sourceFilePath)
            ?: error("source file not found: $sourceFilePath")

        val breakpointType = XDebuggerUtil.getInstance()
            .findBreakpointType(WasmLineBreakpointType::class.java)
        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                val bpManager = XDebuggerManager.getInstance(project).breakpointManager
                val alreadyExists = bpManager.allBreakpoints.any { bp ->
                    bp.type == breakpointType &&
                        bp.sourcePosition?.file?.url == sourceVirtualFile.url &&
                        bp.sourcePosition?.line == breakpointLine - 1
                }
                if (!alreadyExists) {
                    bpManager.addLineBreakpoint(
                        breakpointType,
                        sourceVirtualFile.url,
                        breakpointLine - 1, // 0-based
                        null,
                    )
                }
            }
        }

        // Launch debug session
        val wasmFilePath = "$basePath/$wasmFileName"
        val wasmVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(wasmFilePath)
            ?: error("wasm file not found: $wasmFilePath")

        val selectedEngine = WasmEngine.fromString(engine)
        val dependencies = resolveDependencies(project, wasmVirtualFile)
        val settings = createAndSelectDebugConfiguration(
            project = project,
            wasmVirtualFile = wasmVirtualFile,
            engine = selectedEngine,
            dependencies = dependencies,
        ) {
            this.wasmtimeOptions = wasmtimeOptions
            this.exportName = exportName
            this.programArguments = programArgs
            if (wasmtimePath.isNotBlank()) {
                this.wasmtimePath = wasmtimePath
            }
        }

        val executor = DefaultDebugExecutor.getDebugExecutorInstance()
        onEdt {
            ProgramRunnerUtil.executeConfiguration(settings, executor)
        }

        // Wait for the debug session to pause at the breakpoint
        val result = StringBuilder()
        val deadlineMs = System.currentTimeMillis() + (
             if (SystemInfo.isWindows) 200_000 else 60_000
        )
        var paused = false

        while (System.currentTimeMillis() < deadlineMs) {
            val session = XDebuggerManager.getInstance(project).currentSession
            if (session != null && session.isSuspended) {
                paused = true
                break
            }
            Thread.sleep(500)
        }

        if (!paused) {
            return debugTimeoutReport(
                project = project,
                sourceFilePath = sourceFilePath,
                breakpointLine = breakpointLine,
                wasmFilePath = wasmVirtualFile.path,
                settings = settings,
                timeoutMs = if (SystemInfo.isWindows) 200_000 else 60_000,
            )
        }

        result.appendLine("PAUSED")

        // The IDE's own Variables pane calls computeChildren when the
        // session suspends. That call sends LLDB commands (frame select,
        // __vmctx->set(), frame variable) through the shared
        // LldbCommunicator. We must NOT call computeChildren ourselves
        // because the communicator is not thread-safe for concurrent
        // sendCommandAndCollectOutput calls — the second caller
        // overwrites the first caller's response collector, corrupting
        // both results.
        //
        // Instead, we wait for the IDE's computeChildren to finish
        // (which initializes __vmctx and resolves variables), then
        // send a single `frame variable` command to read the values.
        val session = XDebuggerManager.getInstance(project).currentSession!!

        // Wait for the IDE's own Variables pane computeChildren to
        // finish. It runs on a pooled thread and sends multiple LLDB
        // commands sequentially. 10 seconds is generous enough.
        Thread.sleep(if (SystemInfo.isWindows) 30_000 else 10_000)

        var collectedVariables = collectVariablesViaFrameVariable(session)

        // Retry if variables still look unresolved
        val userVars = collectedVariables.filter {
            it.first != "__vmctx" && it.first != "memory"
        }
        val looksResolved = userVars.isNotEmpty() && userVars.any { (_, value) ->
            value.isNotBlank() && value != "0" && !value.contains("collecting", ignoreCase = true)
                && !value.contains("unavailable", ignoreCase = true)
        }
        if (!looksResolved) {
            Thread.sleep(5_000)
            collectedVariables = collectVariablesViaFrameVariable(session)
        }

        for ((name, value) in collectedVariables) {
            result.appendLine("$name=$value")
        }

        // Resume execution
        ApplicationManager.getApplication().invokeLater {
            session.resume()
        }

        result.appendLine("RESUMED")
        return result.toString().trim()
    }

    private fun debugTimeoutReport(
        project: Project,
        sourceFilePath: String,
        breakpointLine: Int,
        wasmFilePath: String,
        settings: RunnerAndConfigurationSettings,
        timeoutMs: Long,
    ): String {
        val runManager = RunManager.getInstance(project)
        val configuration = settings.configuration as? WasmRunConfiguration
        val session = XDebuggerManager.getInstance(project).currentSession
        val breakpoints = XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints
        val selected = onEdt { runManager.selectedConfiguration }
        val matchingBreakpoints = breakpoints.count { breakpoint ->
            breakpoint.type is WasmLineBreakpointType &&
                breakpoint.sourcePosition?.file?.path == sourceFilePath &&
                breakpoint.sourcePosition?.line == breakpointLine - 1
        }

        return buildString {
            appendLine("TIMEOUT")
            appendLine("timeoutMs=$timeoutMs")
            appendLine("os=${SystemInfo.OS_NAME}")
            appendLine("projectBasePath=${project.basePath.orEmpty()}")
            appendLine("wasmFilePath=$wasmFilePath")
            appendLine("sourceFilePath=$sourceFilePath")
            appendLine("breakpointLine=$breakpointLine")
            appendLine("breakpointsCount=${breakpoints.size}")
            appendLine("matchingBreakpointsCount=$matchingBreakpoints")
            appendLine("selectedConfigurationName=${selected?.name.orEmpty()}")
            appendLine("selectedConfigurationIsExpected=${selected === settings}")
            appendLine("expectedConfigurationName=${settings.name}")
            appendLine("currentSessionClass=${session?.javaClass?.name.orEmpty()}")
            appendLine("currentSessionSuspended=${session?.isSuspended ?: false}")
            appendLine("configurationEngine=${configuration?.engine?.name.orEmpty()}")
            appendLine("configurationWasmtimeOptions=${configuration?.wasmtimeOptions.orEmpty()}")
            appendLine("configurationExportName=${configuration?.exportName.orEmpty()}")
            appendLine("configurationProgramArguments=${configuration?.programArguments.orEmpty()}")
            appendLine("configurationWasmtimePath=${configuration?.wasmtimePath.orEmpty()}")
            appendLine("effectiveWasmtimePath=${WasmRuntimeSettings.getInstance().effectiveWasmtimePath()}")
            appendLine("dependenciesCount=${configuration?.dependencies?.size ?: 0}")
        }.trim()
    }

    @JvmStatic
    fun debugNodeJsWithBreakpointAndInspectVariables(
        project: Project,
        wasmFileName: String,
        sourceFileName: String,
        breakpointLine: Int,
        engine: String,
        nodeOptions: String,
        exportName: String,
        programArgs: String,
        nodePath: String = "",
    ): String {
        removeAllBreakpoints(project)

        val basePath = project.basePath ?: error("project basePath is null")

        // Set breakpoint on the source file
        val sourceFilePath = "$basePath/$sourceFileName"
        val sourceVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(sourceFilePath)
            ?: error("source file not found: $sourceFilePath")

        val breakpointType = XDebuggerUtil.getInstance()
            .findBreakpointType(WasmLineBreakpointType::class.java)
        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                val bpManager = XDebuggerManager.getInstance(project).breakpointManager
                val alreadyExists = bpManager.allBreakpoints.any { bp ->
                    bp.type == breakpointType &&
                        bp.sourcePosition?.file?.url == sourceVirtualFile.url &&
                        bp.sourcePosition?.line == breakpointLine - 1
                }
                if (!alreadyExists) {
                    bpManager.addLineBreakpoint(
                        breakpointType,
                        sourceVirtualFile.url,
                        breakpointLine - 1, // 0-based
                        null,
                    )
                }
            }
        }

        // Launch debug session
        val wasmFilePath = "$basePath/$wasmFileName"
        val wasmVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(wasmFilePath)
            ?: error("wasm file not found: $wasmFilePath")

        val selectedEngine = WasmEngine.fromString(engine)
        val dependencies = resolveDependencies(project, wasmVirtualFile)
        val settings = createAndSelectDebugConfiguration(
            project = project,
            wasmVirtualFile = wasmVirtualFile,
            engine = selectedEngine,
            dependencies = dependencies,
        ) {
            this.nodeOptions = nodeOptions
            this.exportName = exportName
            this.programArguments = programArgs
            if (nodePath.isNotBlank()) {
                this.nodePath = nodePath
            }
        }

        val executor = DefaultDebugExecutor.getDebugExecutorInstance()
        onEdt {
            ProgramRunnerUtil.executeConfiguration(settings, executor)
        }

        // Wait for the debug session to pause at the breakpoint
        val result = StringBuilder()
        val deadlineMs = System.currentTimeMillis() + (
             if (SystemInfo.isWindows) 200_000 else 60_000
        )
        var paused = false

        while (System.currentTimeMillis() < deadlineMs) {
            val session = XDebuggerManager.getInstance(project).currentSession
            if (session != null && session.isSuspended) {
                paused = true
                break
            }
            Thread.sleep(500)
        }

        if (!paused) {
            return "TIMEOUT"
        }

        result.appendLine("PAUSED")

        // Wait for the IDE's own Variables pane computeChildren to finish.
        Thread.sleep(if (SystemInfo.isWindows) 30_000 else 10_000)

        val session = XDebuggerManager.getInstance(project).currentSession!!
        val collectedVariables = collectVariablesViaXDebugger(session)

        for ((name, value) in collectedVariables) {
            result.appendLine("$name=$value")
        }

        // Resume execution
        ApplicationManager.getApplication().invokeLater {
            session.resume()
        }

        result.appendLine("RESUMED")
        return result.toString().trim()
    }

    /**
     * Starts a Node.js CDP session and leaves it paused at the requested DWARF breakpoint.
     * The paired state and resume calls are used only by the opt-in What's New screenshot flow.
     */
    @JvmStatic
    fun startNodeJsDebugWithBreakpointForCapture(
        project: Project,
        wasmFileName: String,
        sourceFileName: String,
        breakpointLine: Int,
        nodeOptions: String,
        exportName: String,
        programArgs: String,
        nodePath: String,
    ) {
        startWasmDebugPausedAtBreakpoint(
            project = project,
            wasmFileName = wasmFileName,
            sourceFileName = sourceFileName,
            breakpointLine = breakpointLine,
            engine = WasmEngine.NODE_JS.name,
            runtimeOptions = nodeOptions,
            exportName = exportName,
            programArgs = programArgs,
            runtimePath = nodePath,
        )
    }

    /**
     * Starts a debug session for [wasmFileName] with the given [engine] and
     * leaves it suspended at the DWARF breakpoint in [sourceFileName]:[breakpointLine].
     *
     * [runtimeOptions] and [runtimePath] are the engine's own options/executable
     * (`nodeOptions`/`nodePath` for Node.js, `wasmtimeOptions`/`wasmtimePath` for
     * Wasmtime). Unlike [debugWithBreakpointAndInspectVariables] this does not
     * resume: the caller inspects the paused session (debugger-tab state,
     * stepping) and is responsible for resuming or stopping it.
     */
    @JvmStatic
    fun startWasmDebugPausedAtBreakpoint(
        project: Project,
        wasmFileName: String,
        sourceFileName: String,
        breakpointLine: Int,
        engine: String,
        runtimeOptions: String,
        exportName: String,
        programArgs: String,
        runtimePath: String,
    ) {
        removeAllBreakpoints(project)

        val basePath = project.basePath ?: error("project basePath is null")
        val sourceFilePath = "$basePath/$sourceFileName"
        val sourceVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(sourceFilePath)
            ?: error("source file not found: $sourceFilePath")
        addLineBreakpointIfAbsent(project, sourceVirtualFile, breakpointLine)

        val wasmFilePath = "$basePath/$wasmFileName"
        val wasmVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(wasmFilePath)
            ?: error("wasm file not found: $wasmFilePath")
        val selectedEngine = WasmEngine.fromString(engine)
        val settings = createAndSelectDebugConfiguration(
            project = project,
            wasmVirtualFile = wasmVirtualFile,
            engine = selectedEngine,
            dependencies = resolveDependencies(project, wasmVirtualFile),
        ) {
            this.exportName = exportName
            this.programArguments = programArgs
            when (selectedEngine) {
                WasmEngine.NODE_JS -> {
                    this.nodeOptions = runtimeOptions
                    if (runtimePath.isNotBlank()) this.nodePath = runtimePath
                }
                WasmEngine.WASMTIME -> {
                    this.wasmtimeOptions = runtimeOptions
                    if (runtimePath.isNotBlank()) this.wasmtimePath = runtimePath
                }
                else -> error("Paused-at-breakpoint sessions support NODE_JS and WASMTIME, got $engine")
            }
        }

        onEdt {
            ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance())
        }

        val timeoutMs = if (SystemInfo.isWindows) 200_000L else 60_000L
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadlineMs) {
            val session = XDebuggerManager.getInstance(project).currentSession
            if (session?.isSuspended == true) return
            Thread.sleep(500)
        }
        error(
            debugTimeoutReport(
                project = project,
                sourceFilePath = sourceFilePath,
                breakpointLine = breakpointLine,
                wasmFilePath = wasmVirtualFile.path,
                settings = settings,
                timeoutMs = timeoutMs,
            )
        )
    }

    /**
     * Reports what the "Wasm" debugger tab currently presents for the project's
     * current debug session, engine-independently (CDP or LLDB-backed).
     *
     * A missing or already stopped session is reported as `sessionActive=false`
     * rather than an error, so callers can poll this across resume/pause
     * transitions and session shutdown.
     */
    @JvmStatic
    fun wasmDebuggerTabState(project: Project): List<String> = onEdt {
        val session = XDebuggerManager.getInstance(project).currentSession?.takeIf { !it.isStopped }
        val state = when (val process = session?.debugProcess) {
            null -> WasmDebuggerTabState.NO_SESSION
            is CdpDebugProcess -> process.wasmTabState()
            is WasmDebugProcess -> process.wasmTabState()
            else -> error("Unexpected debug process for the Wasm debugger tab: ${process.javaClass.name}")
        }
        listOf(
            "schema=hexana-wasm-debugger-tab-state",
            "version=1",
            "sessionActive=${state.sessionActive}",
            "sessionSuspended=${state.sessionSuspended}",
            "tabRegistered=${state.tabRegistered}",
            "tabSelected=${state.tabSelected}",
            "disassemblyRowCount=${state.disassemblyRowCount}",
            "selectedRow=${state.selectedRow}",
            "selectedOffset=${state.selectedOffset}",
            "selectedInstruction=${state.selectedInstruction}",
            "operandStackRowCount=${state.operandStackRowCount}",
            "selectedModuleId=${state.selectedModuleId?.toString().orEmpty()}",
        )
    }

    /**
     * Issues a step in the current debug session through the same
     * [com.intellij.xdebugger.XDebugSession] entry points as the debugger
     * toolbar actions. [kind] is `over`, `into`, or `out`.
     */
    @JvmStatic
    fun stepInWasmDebugSession(project: Project, kind: String) {
        onEdt {
            val session = XDebuggerManager.getInstance(project).currentSession
                ?: error("No active debug session to step in")
            when (kind) {
                "over" -> session.stepOver(false)
                "into" -> session.stepInto()
                "out" -> session.stepOut()
                else -> error("Unknown step kind '$kind'; expected over, into, or out")
            }
        }
    }

    /** Stops the current debug session, if any, so a paused session cannot block IDE shutdown. */
    @JvmStatic
    fun stopWasmDebugSession(project: Project) {
        onEdt {
            XDebuggerManager.getInstance(project).currentSession?.takeIf { !it.isStopped }?.stop()
        }
    }

    private fun addLineBreakpointIfAbsent(
        project: Project,
        sourceVirtualFile: VirtualFile,
        breakpointLine: Int,
    ) {
        val breakpointType = XDebuggerUtil.getInstance()
            .findBreakpointType(WasmLineBreakpointType::class.java)
        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                val bpManager = XDebuggerManager.getInstance(project).breakpointManager
                if (bpManager.allBreakpoints.none { breakpoint ->
                        breakpoint.type == breakpointType &&
                            breakpoint.sourcePosition?.file?.url == sourceVirtualFile.url &&
                            breakpoint.sourcePosition?.line == breakpointLine - 1
                    }
                ) {
                    bpManager.addLineBreakpoint(breakpointType, sourceVirtualFile.url, breakpointLine - 1, null)
                }
            }
        }
    }

    @JvmStatic
    fun startWasmtimeDebugWithBreakpointForCapture(
        project: Project,
        wasmFileName: String,
        sourceFileName: String,
        breakpointLine: Int,
        wasmtimeOptions: String,
        exportName: String,
        programArgs: String,
        wasmtimePath: String,
        lldbPath: String,
    ) {
        removeAllBreakpoints(project)

        val basePath = project.basePath ?: error("project basePath is null")
        val sourceFilePath = "$basePath/$sourceFileName"
        val sourceVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(sourceFilePath)
            ?: error("source file not found: $sourceFilePath")
        val breakpointType = XDebuggerUtil.getInstance()
            .findBreakpointType(WasmLineBreakpointType::class.java)
        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                XDebuggerManager.getInstance(project).breakpointManager.addLineBreakpoint(
                    breakpointType,
                    sourceVirtualFile.url,
                    breakpointLine - 1,
                    null,
                )
            }
        }

        val wasmFilePath = "$basePath/$wasmFileName"
        val wasmVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(wasmFilePath)
            ?: error("wasm file not found: $wasmFilePath")
        WasmRuntimeSettings.getInstance().lldbPathInUi = lldbPath
        val settings = createAndSelectDebugConfiguration(
            project = project,
            wasmVirtualFile = wasmVirtualFile,
            engine = WasmEngine.WASMTIME,
            dependencies = resolveDependencies(project, wasmVirtualFile),
        ) {
            this.wasmtimeOptions = wasmtimeOptions
            this.exportName = exportName
            this.programArguments = programArgs
            this.wasmtimePath = wasmtimePath
        }

        onEdt {
            ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance())
        }

        val timeoutMs = if (SystemInfo.isWindows) 200_000L else 60_000L
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadlineMs) {
            val session = XDebuggerManager.getInstance(project).currentSession
            if (session?.isSuspended == true && session.debugProcess is WasmtimeGdbDebugProcess) return
            Thread.sleep(500)
        }
        error(
            debugTimeoutReport(
                project = project,
                sourceFilePath = sourceFilePath,
                breakpointLine = breakpointLine,
                wasmFilePath = wasmVirtualFile.path,
                settings = settings,
                timeoutMs = timeoutMs,
            ),
        )
    }

    /** Starts a Component Model session paused at a known gdbstub guest address for an opt-in capture. */
    @JvmStatic
    fun startWasmtimeComponentDebugPausedForCapture(
        project: Project,
        wasmFileName: String,
        moduleId: Int,
        moduleRelativeOffset: Int,
        wasmtimePath: String,
        lldbPath: String,
    ) {
        require(moduleId >= 0) { "moduleId must not be negative: $moduleId" }
        require(moduleRelativeOffset >= 0) { "moduleRelativeOffset must not be negative: $moduleRelativeOffset" }
        removeAllBreakpoints(project)

        val basePath = project.basePath ?: error("project basePath is null")
        val wasmVirtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath("$basePath/$wasmFileName")
            ?: error("wasm file not found: $wasmFileName")
        WasmRuntimeSettings.getInstance().lldbPathInUi = lldbPath
        val captureAddress = 0x4000000000000000uL or
            (moduleId.toULong() shl 32) or moduleRelativeOffset.toULong()
        val settings = createAndSelectDebugConfiguration(
            project = project,
            wasmVirtualFile = wasmVirtualFile,
            engine = WasmEngine.WASMTIME,
            dependencies = resolveDependencies(project, wasmVirtualFile),
        ) {
            this.wasmtimePath = wasmtimePath
            this.gdbstubCaptureAddress = captureAddress
        }

        onEdt {
            ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance())
        }

        val timeoutMs = if (SystemInfo.isWindows) 200_000L else 60_000L
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadlineMs) {
            val session = XDebuggerManager.getInstance(project).currentSession
            if (session?.isSuspended == true && session.debugProcess is WasmtimeGdbDebugProcess) return
            Thread.sleep(500)
        }
        error(
            "Timed out waiting for Component Model debugger capture stop at module $moduleId " +
                "offset 0x${moduleRelativeOffset.toString(16)} after ${timeoutMs}ms",
        )
    }

    @JvmStatic
    fun wasmtimeDebuggerCaptureState(project: Project): List<String> = onEdt {
        val session = XDebuggerManager.getInstance(project).currentSession
            ?: error("No active debugger session for Wasmtime What's New capture")
        val process = session.debugProcess as? WasmtimeGdbDebugProcess
            ?: error("Expected WasmtimeGdbDebugProcess, got ${session.debugProcess.javaClass.name}")
        val state = process.whatsNewCaptureState()
        buildList {
            add("schema=hexana-wasmtime-debugger-capture-state")
            add("version=1")
            add("sessionSuspended=${state.sessionSuspended}")
            add("engine=${state.engine}")
            add("wasmTabAvailable=${state.wasmTabAvailable}")
            add("wasmTabSelected=${state.wasmTabSelected}")
            add("disassemblyRowCount=${state.disassemblyRowCount}")
            add("selectedDisassemblyRow=${state.selectedDisassemblyRow}")
            add("selectedOffset=${state.selectedOffset?.toString().orEmpty()}")
            add("selectedInstruction=${state.selectedInstruction.orEmpty()}")
            state.operandRows.forEach { row ->
                add("operand=${row.index}|${row.type}|${row.value}")
            }
        }
    }

    @JvmStatic
    fun selectDebuggerConsoleForCapture(project: Project) {
        val (ui, content) = onEdt {
            val ui = XDebugManagerProxy.getInstance()
                .getCurrentSessionProxy(project)
                ?.sessionTab
                ?.ui
                ?: error("No UI-visible debugger session for Debugger Console What's New capture")
            val content = ui.findContent("HexanaDebuggerConsole")
                ?: error("Debugger Console content is not registered in the visible debugger layout")
            ui.selectAndFocus(content, true, true)
            ui to content
        }

        val deadlineMs = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadlineMs) {
            val isVisibleAndSelected = onEdt {
                ui.contentManager.selectedContent === content && content.component.isShowing
            }
            if (isVisibleAndSelected) return
            Thread.sleep(50)
        }
        error("Debugger Console did not become visible after selection")
    }

    @JvmStatic
    fun enterDebuggerConsoleCommandForCapture(project: Project, command: String) {
        onEdt {
            val ui = XDebugManagerProxy.getInstance()
                .getCurrentSessionProxy(project)
                ?.sessionTab
                ?.ui
                ?: error("No UI-visible debugger session for Debugger Console What's New capture")
            val content = ui.findContent("HexanaDebuggerConsole")
                ?: error("Debugger Console content is not registered in the visible debugger layout")
            check(ui.contentManager.selectedContent === content && content.component.isShowing) {
                "Debugger Console is not visible before command entry"
            }
            val input = findDescendant(content.component, JBTextField::class.java)
                ?: error("Debugger Console input field is not present")
            input.text = command
            input.requestFocusInWindow()
            input.revalidate()
            input.repaint()
            content.component.revalidate()
            content.component.repaint()
        }
    }

    @JvmStatic
    fun submitDebuggerConsoleCommandForCapture(project: Project, expectedOutput: String) {
        val console = onEdt {
            val ui = XDebugManagerProxy.getInstance()
                .getCurrentSessionProxy(project)
                ?.sessionTab
                ?.ui
                ?: error("No UI-visible debugger session for Debugger Console What's New capture")
            val content = ui.findContent("HexanaDebuggerConsole")
                ?: error("Debugger Console content is not registered in the visible debugger layout")
            check(ui.contentManager.selectedContent === content && content.component.isShowing) {
                "Debugger Console is not visible before command submission"
            }
            val input = findDescendant(content.component, JBTextField::class.java)
                ?: error("Debugger Console input field is not present")
            val console = findDescendant(content.component, ConsoleViewImpl::class.java)
                ?: error("Debugger Console output view is not present")
            check(input.text.isNotBlank()) { "Debugger Console command is empty before submission" }
            input.postActionEvent()
            console
        }

        val deadlineMs = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadlineMs) {
            val hasOutput = onEdt { console.editor?.document?.text?.contains(expectedOutput) == true }
            if (hasOutput) {
                onEdt {
                    console.flushDeferredText()
                    console.scrollToEnd()
                    console.component.revalidate()
                    console.component.repaint()
                }
                return
            }
            Thread.sleep(50)
        }
        error("Debugger Console did not render expected output: $expectedOutput")
    }

    @JvmStatic
    fun terminateDebuggerForCapture(project: Project) {
        onEdt {
            XDebuggerManager.getInstance(project).currentSession?.stop()
        }
    }

    private fun <T : Component> findDescendant(root: Component, type: Class<T>): T? {
        if (type.isInstance(root)) return type.cast(root)
        if (root is Container) {
            for (child in root.components) {
                findDescendant(child, type)?.let { return it }
            }
        }
        return null
    }

    @JvmStatic
    fun cdpDebuggerCaptureState(project: Project): List<String> = onEdt {
        val session = XDebuggerManager.getInstance(project).currentSession
            ?: error("No active debugger session for What's New capture")
        val process = session.debugProcess as? CdpDebugProcess
            ?: error("Expected CdpDebugProcess for What's New capture, got ${session.debugProcess.javaClass.name}")
        val state = process.whatsNewCaptureState()
        listOf(
            "schema=hexana-cdp-debugger-capture-state",
            "version=1",
            "sessionSuspended=${state.sessionSuspended}",
            "wasmFrame=${state.wasmFrame}",
            "wasmTabRegistered=${state.wasmTabRegistered}",
            "disassemblyRowCount=${state.disassemblyRowCount}",
            "selectedDisassemblyRow=${state.selectedDisassemblyRow}",
            "operandStackRowCount=${state.operandStackRowCount}",
        )
    }

    @JvmStatic
    fun resumeDebuggerForCapture(project: Project) {
        onEdt {
            XDebuggerManager.getInstance(project).currentSession?.takeIf { it.isSuspended }?.resume()
        }
    }

    private fun removeAllBreakpoints(project: Project) {
        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                val bpManager = XDebuggerManager.getInstance(project).breakpointManager
                bpManager.allBreakpoints.forEach { bpManager.removeBreakpoint(it) }
            }
        }
    }

    private fun resolveDependencies(
        project: Project,
        wasmVirtualFile: VirtualFile,
    ): List<String> =
        ApplicationManager.getApplication().runReadAction<List<String>> {
            val wasmBuffer = wasmVirtualFile.toCommonByteBuffer()
                ?: return@runReadAction emptyList()
            WasmDependencyResolver.resolveDependencies(wasmBuffer, project, excludeFile = wasmVirtualFile).resolved
                .map { (name, path) -> "$name=$path" }
        }

    private fun createAndSelectDebugConfiguration(
        project: Project,
        wasmVirtualFile: VirtualFile,
        engine: WasmEngine,
        dependencies: List<String>,
        configure: WasmRunConfiguration.() -> Unit,
    ): RunnerAndConfigurationSettings =
        onEdt {
            val runManager = RunManager.getInstance(project)
            val configurationType = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
            val factory = configurationType.configurationFactories.first { it is WasmConfigurationFactory }
            val configName = "test-debug-bp-${wasmVirtualFile.nameWithoutExtension}"
            val settings = runManager.createConfiguration(configName, factory)
            (settings.configuration as WasmRunConfiguration).apply {
                this.wasmFilePath = wasmVirtualFile.path
                this.workingDirectory = wasmVirtualFile.parent?.path ?: ""
                this.engine = engine
                this.dependencies = dependencies
                configure()
            }
            runManager.addConfiguration(settings)
            runManager.selectedConfiguration = settings
            settings
        }

    private fun <T> onEdt(action: () -> T): T {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            return action()
        }

        var result: Result<T>? = null
        app.invokeAndWait {
            result = runCatching(action)
        }
        return result!!.getOrThrow()
    }

    /**
     * Collects variables by sending a single `frame variable` command
     * through the [LldbCommunicator]. This avoids calling
     * [com.intellij.xdebugger.frame.XStackFrame.computeChildren]
     * which would send multiple LLDB commands that can interleave
     * with the IDE's own Variables pane (the communicator is not
     * thread-safe for concurrent `sendCommandAndCollectOutput` calls).
     *
     * The caller must ensure that `__vmctx->set()` has already been
     * called (e.g. by waiting for the IDE's own `computeChildren`
     * to finish first).
     */

    /**
     * Collects variables from the current stack frame using the
     * XDebugger framework's [XStackFrame.computeChildren] API.
     * This works for any debug backend (CDP, LLDB, etc.) as it
     * goes through the standard IDE variable resolution path.
     */
    private fun collectVariablesViaXDebugger(
        session: com.intellij.xdebugger.XDebugSession,
    ): List<Pair<String, String>> {
        val frame = session.currentStackFrame ?: return emptyList()
        val variables = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val latch = java.util.concurrent.CountDownLatch(1)

        frame.computeChildren(object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                for (i in 0 until children.size()) {
                    val name = children.getName(i)
                    val xValue = children.getValue(i)
                    val valueLatch = java.util.concurrent.CountDownLatch(1)
                    val valueHolder = arrayOfNulls<String>(1)

                    xValue.computePresentation(object : XValueNode {
                        override fun setPresentation(
                            icon: javax.swing.Icon?,
                            type: String?,
                            value: String,
                            hasChildren: Boolean,
                        ) {
                            valueHolder[0] = value
                            valueLatch.countDown()
                        }

                        override fun setPresentation(
                            icon: javax.swing.Icon?,
                            presentation: XValuePresentation,
                            hasChildren: Boolean,
                        ) {
                            valueHolder[0] = presentation.toString()
                            valueLatch.countDown()
                        }

                        override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) {}
                    }, XValuePlace.TREE)

                    valueLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    variables.add(name to (valueHolder[0] ?: ""))
                }
                if (last) latch.countDown()
            }

            override fun tooManyChildren(remaining: Int) { latch.countDown() }
            override fun tooManyChildren(remaining: Int, childrenCallback: Runnable) { latch.countDown() }
            override fun setAlreadySorted(value: Boolean) {}
            override fun setErrorMessage(errorMessage: String) { latch.countDown() }
            override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) { latch.countDown() }
            override fun setMessage(message: String, icon: javax.swing.Icon?, attributes: com.intellij.ui.SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) { latch.countDown() }
            override fun isObsolete(): Boolean = false
        })

        latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        return variables
    }

    private fun collectVariablesViaFrameVariable(
        session: com.intellij.xdebugger.XDebugSession,
    ): List<Pair<String, String>> {
        val debugProcess = session.debugProcess
        if (debugProcess !is WasmDebugProcess) return emptyList()
        val lldb = debugProcess.getLldb() ?: return emptyList()

        val lines = lldb.sendCommandAndCollectOutput("frame variable")
        val variables = WasmLocalVariable.parseFrameVariableOutput(
            lines, filterHidden = false,
        )

        return variables.map { it.name to it.presentationValue }
    }
}
