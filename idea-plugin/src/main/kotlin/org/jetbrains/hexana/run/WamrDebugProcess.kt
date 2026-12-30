package org.jetbrains.hexana.run

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.xdebugger.XDebugSession
import org.jetbrains.hexana.shared.wasmModuleIdForGdbPc
import org.jetbrains.hexana.shared.wasmOffsetForGdbPc

/**
 * A debug process for the WAMR runtime that extends [WasmDebugProcess]
 * with WAMR-specific lifecycle management.
 *
 * WAMR uses a GDB remote debug stub model:
 * - `iwasm -g=host:port module.wasm` runs as a separate process.
 * - LLDB connects via `process connect --plugin wasm connect://host:port`.
 *
 * This class manages both the iwasm process (the debuggee) and the
 * LLDB process (the debugger), connecting them during session
 * initialization and tearing both down on stop.
 */
class WamrDebugProcess internal constructor(
    session: XDebugSession,
    console: ExecutionConsole,
    lldbProcessHandler: ProcessHandler,
    /** The runtime serving the gdbstub; null when the session attached to a process the IDE did not start. */
    private val iwasmProcessHandler: ProcessHandler?,
    lldb: LldbCommunicator?,
    private val debugHost: String,
    private val debugPort: Int,
    executedWasmPath: String? = null,
    engine: WasmEngine = WasmEngine.WAMR,
    lldbPath: String? = null,
    private val limits: DebugStartLimits = DebugStartLimits.WAMR,
) : WasmDebugProcess(
    session,
    console,
    lldbProcessHandler,
    lldb,
    compositionUsed = false,
    dwarfInjected = false,
    engine = engine,
    executedWasmPath = executedWasmPath,
    lldbPath = lldbPath,
) {

    // For WAMR, `process connect --plugin wasm` must be the very
    // first LLDB command. Any `breakpoint set` commands issued
    // beforehand create a "dummy target" that prevents the wasm
    // process plugin from creating a proper process (the connect
    // silently fails and `continue` errors with "Command requires
    // a current process"). Defer breakpoints until after connect.
    override val deferBreakpointsToLldb: Boolean
        get() = true

    /**
     * Enable per-instruction stepping while the Wasm disassembly tab is
     * selected. WAMR's stub advertises `vCont;c;C;s;S` and its debug
     * interpreter single-steps one wasm instruction per `s` packet
     * (verified live against WAMR 2.4.5: `thread step-inst` advanced
     * the PC by exactly one instruction, and resume afterwards was
     * clean), so the same pipeline as [WasmtimeGdbDebugProcess] applies.
     */
    override val supportsInstructionStepping: Boolean = true

    /** WAMR sessions use the LLDB-over-wasm-gdbstub transport. */
    override val consoleSessionKind: ConsoleSessionKind
        get() = ConsoleSessionKind.LLDB_WAMR

    /**
     * PC-to-wasm-location translation for the WAMR gdbstub. Same address
     * scheme as the wasmtime gdbstub: LLDB's wasm process plugin reports
     * PCs as `0x4000000000000000 | (<module id> << 32) | <byte offset>`, so
     * both halves come straight from the PC — no addrmap needed. WAMR runs
     * core modules only, so the id is 0 in practice.
     */
    override fun wasmLocationForPc(communicator: LldbCommunicator, pc: ULong): WasmStopLocation =
        WasmStopLocation(moduleId = wasmModuleIdForGdbPc(pc), offset = wasmOffsetForGdbPc(pc))

    override fun sessionInitialized() {
        // Do NOT call super.sessionInitialized() — the parent
        // implementation calls lldb.runProcess() which sends `run`
        // to LLDB, but for WAMR the process is already running via
        // iwasm and LLDB is connected as a remote debugger. So
        // register the "Wasm" tab resume listener here.
        registerWasmTabClearOnResume()

        val communicator = getLldb() ?: return
        // Connecting and setting the breakpoints wait for LLDB.
        ApplicationManager.getApplication().executeOnPooledThread { connectAndStart(communicator) }
    }

    private fun connectAndStart(communicator: LldbCommunicator) {
        // Connect LLDB to the WAMR GDB remote stub.
        //
        // WAMR uses its own Wasm process plugin in LLDB, so the
        // connect command must specify `--plugin wasm` and use the
        // `connect://host:port` URL scheme.
        //
        // Do NOT issue `target create` before connecting. The WAMR
        // wasm process plugin creates its own target from the remote
        // stub. A pre-existing local target from `target create`
        // interferes with the plugin and causes `process connect`
        // to silently fail (no process is created, and subsequent
        // commands like `continue` error with "Command requires a
        // current process").
        val connected = connectWithRetry(communicator)
        if (session.isStopped) return
        if (!connected) {
            if (hasLldbEnded()) return
            LOG.warn(
                "Failed to connect LLDB to WAMR debug stub at " +
                    "$debugHost:$debugPort after ${limits.connectAttempts} attempts"
            )
            session.reportMessage(
                "Failed to connect LLDB to the WAMR debug server at " +
                    "$debugHost:$debugPort. Make sure iwasm was built with " +
                    "debug support (WAMR_BUILD_DEBUG_INTERP=1) and that " +
                    "LLDB 22+ with the Wasm process plugin is configured.",
                com.intellij.openapi.ui.MessageType.ERROR,
            )
            iwasmProcessHandler?.endProcess()
            finishSessionWhenDebugTabMounted()
            return
        }

        reportDebugInfo()

        // WAMR's initial `trace` stop may already be at a user breakpoint
        // (e.g. on the first line of the function). `continue` would then
        // run past it, so the start checks the first stop before resuming.
        startDebugServerSession(communicator)
    }

    /**
     * Attempts to connect LLDB to the WAMR debug stub, retrying up
     * to [DebugStartLimits.connectAttempts] times with a delay between attempts.
     *
     * Sends the `process connect` command directly (not via
     * [LldbCommunicator.sendCommandAndCollectOutput]) and then waits
     * for a stop event in the queue. A successful connection always
     * produces a stop event (typically `stop reason = trace`), which
     * is the most reliable signal that the connection is established.
     *
     * The marker-based output collection approach is intentionally
     * avoided here because `process connect` is a blocking LLDB
     * command whose output may arrive asynchronously (outside the
     * command response stream), causing the marker-based collector
     * to miss the "Process 1 stopped" text or time out.
     *
     * @return `true` if the connection was established successfully.
     */
    private fun connectWithRetry(communicator: LldbCommunicator): Boolean {
        val connectCmd = "process connect --plugin wasm connect://$debugHost:$debugPort"

        for (attempt in 1..limits.connectAttempts) {
            if (hasLldbEnded()) return false
            LOG.info("WAMR connect attempt $attempt/${limits.connectAttempts}: $connectCmd")

            communicator.sendCommand(connectCmd)

            // Wait for a stop event that proves the connection succeeded.
            // A successful `process connect` produces a stop like
            //   `* thread #1, name = 'nobody', stop reason = trace`
            // which the LldbCommunicator parses into a StopEvent.
            val event = communicator.waitForStopEvent(limits.connectWaitMs)
            // The end of LLDB is an event too, but no connection.
            if (hasLldbEnded()) return false

            if (event != null) {
                LOG.info("Successfully connected to WAMR debug stub on attempt $attempt (event: $event)")
                markConnectedToDebugServer()
                return true
            }

            LOG.warn("WAMR connect attempt $attempt: no stop event within timeout")

            if (attempt < limits.connectAttempts) {
                Thread.sleep(limits.connectPauseMs)
            }
        }
        return false
    }

    override fun stop() {
        super.stop()
        // An attached session leaves the runtime running; LLDB detached from it.
        val runtime = iwasmProcessHandler ?: return
        if (!runtime.isProcessTerminated) {
            runtime.destroyProcess()
        }
    }

    /** Attached sessions own no runtime process, so stopping them detaches. */
    override val detachOnStop: Boolean
        get() = iwasmProcessHandler == null

    /** The `host:port` of the gdbstub this session is connected to. */
    internal val debugEndpoint: String
        get() = "$debugHost:$debugPort"

    companion object {
        private val LOG = Logger.getInstance(WamrDebugProcess::class.java)
    }
}
