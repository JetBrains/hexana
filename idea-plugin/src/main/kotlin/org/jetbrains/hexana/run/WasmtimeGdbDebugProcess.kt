package org.jetbrains.hexana.run

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.xdebugger.XDebugSession
import org.jetbrains.hexana.shared.wasmModuleIdForGdbPc
import org.jetbrains.hexana.shared.wasmOffsetForGdbPc
import org.jetbrains.hexana.wasisdk.WasiSdkOffer

/**
 * Debug process for Wasmtime's built-in gdbstub guest debugger.
 *
 * Instead of wrapping wasmtime under LLDB (the legacy JIT approach), this
 * process launches wasmtime separately with `-g <host>:<port>` and then
 * connects a plain LLDB instance via the wasm process plugin:
 *
 * ```
 * process connect --plugin wasm connect://127.0.0.1:<port>
 * ```
 *
 * Wasmtime 44+ with gdbstub support exposes DWARF debug info directly from
 * the wasm binary.  LLDB reads it via the wasm process plugin without any
 * JIT loader or addrmap machinery.  PC-to-wasm-offset translation is the
 * low 32 bits of the LLDB PC value (`pc and 0xFFFFFFFF`), encoding the wasm
 * file byte offset directly.
 *
 * This mirrors [WamrDebugProcess]: same connect-with-retry pattern, same
 * lifecycle (stop terminates the wasmtime process), same deferred-breakpoint
 * scheme so `process connect` is the very first LLDB command.
 */
class WasmtimeGdbDebugProcess internal constructor(
    session: XDebugSession,
    console: ExecutionConsole,
    lldbProcessHandler: ProcessHandler,
    /** The runtime serving the gdbstub; null when the session attached to a process the IDE did not start. */
    private val wasmtimeProcessHandler: ProcessHandler?,
    lldb: LldbCommunicator?,
    private val debugHost: String,
    private val debugPort: Int,
    executedWasmPath: String?,
    private val captureGdbstubAddress: ULong? = null,
    lldbPath: String? = null,
    /** Whether the runtime said that its debug server listens. If not, LLDB is not the reason for a failed connection. */
    private val serverAnnounced: Boolean = true,
    private val limits: DebugStartLimits = DebugStartLimits.WASMTIME,
) : WasmDebugProcess(
    session,
    console,
    lldbProcessHandler,
    lldb,
    compositionUsed = false,
    dwarfInjected = false,
    engine = WasmEngine.WASMTIME,
    executedWasmPath = executedWasmPath,
    lldbPath = lldbPath,
) {

    @Volatile
    private var captureBreakpointPending = captureGdbstubAddress != null

    // `process connect --plugin wasm` must be the very first LLDB
    // command; defer breakpoints until after the connection is ready.
    override val deferBreakpointsToLldb: Boolean
        get() = true

    /**
     * Enable per-instruction stepping when the Wasm disassembly tab is
     * selected. In gdbstub mode the PC encodes the wasm byte offset
     * directly, so `thread step-inst` / `thread step-inst-over` advance
     * by exactly one wasm instruction and the disassembly tab updates
     * correctly through the existing stop -> wasmLocationForPc pipeline.
     */
    override val supportsInstructionStepping: Boolean = true

    /** Wasmtime gdbstub sessions use LLDB connected via the wasm process plugin. */
    override val consoleSessionKind: ConsoleSessionKind
        get() = ConsoleSessionKind.LLDB_WASMTIME_GDBSTUB

    /** Gdbstub breakpoints live in the stub; there is no JIT trap to skip. */
    override val usesJitTrapWorkaround: Boolean = false

    /** LLDB `expression` aborts on wasm targets; use `frame variable` only. */
    override val guestOnlyDebugging: Boolean = true

    override fun sessionInitialized() {
        // Do NOT call super.sessionInitialized(): the parent issues `run`
        // which is wrong here — wasmtime is already running and LLDB is
        // connected as a remote debugger (same as WAMR).
        val communicator = getLldb() ?: return
        // Connecting and setting the breakpoints wait for LLDB.
        ApplicationManager.getApplication().executeOnPooledThread { connectAndStart(communicator) }
    }

    private fun connectAndStart(communicator: LldbCommunicator) {
        val connected = connectWithRetry(communicator)
        if (session.isStopped) return
        if (!connected) {
            if (hasLldbEnded()) return
            LOG.warn(
                "Failed to connect LLDB to Wasmtime gdbstub at " +
                    "$debugHost:$debugPort after ${limits.connectAttempts} attempts"
            )
            session.reportMessage(
                "Failed to connect LLDB to the Wasmtime debug server at " +
                    "$debugHost:$debugPort. Make sure the installed wasmtime " +
                    "supports guest debugging (-g / --gdbstub; needs wasmtime 44+) " +
                    "and that LLDB with the Wasm process plugin is configured.",
                com.intellij.openapi.ui.MessageType.ERROR,
            )
            wasmtimeProcessHandler?.endProcess()
            finishSessionWhenDebugTabMounted()
            return
        }

        reportDebugInfo()
        startDebugServerSession(communicator) {
            captureGdbstubAddress?.let { address ->
                communicator.sendCommand("breakpoint set --address 0x${address.toString(16)}")
            }
        }
    }

    /**
     * PC-to-wasm-location translation for the wasmtime gdbstub.
     *
     * In gdbstub mode, LLDB reports PCs as
     * `0x4000000000000000 | (<module id> << 32) | <byte offset in that module>`, so
     * both halves are read straight out of the PC — no addrmap or JIT loader needed.
     * The offset counts from the addressed module's own start, which is why a
     * component's stops resolve against its embedded core modules rather than
     * against the component file.
     */
    override fun wasmLocationForPc(communicator: LldbCommunicator, pc: ULong): WasmStopLocation =
        WasmStopLocation(moduleId = wasmModuleIdForGdbPc(pc), offset = wasmOffsetForGdbPc(pc))

    override fun consumeCaptureBreakpoint(event: LldbCommunicator.StopEvent.BreakpointHit): Boolean {
        // Wasmtime's internal traps have no LLDB breakpoint id. The opt-in
        // capture helper installs the only address breakpoint in its session,
        // so accepting an identified hit here cannot mistake a trap for the
        // requested guest stop.
        if (!captureBreakpointPending || event.breakpointId.isBlank()) return false
        captureBreakpointPending = false
        return true
    }

    /**
     * Attempts to connect LLDB to the Wasmtime gdbstub, retrying up to
     * [DebugStartLimits.connectAttempts] times. Mirrors [WamrDebugProcess.connectWithRetry].
     *
     * A successful connection produces a stop event (SIGTRAP at pc 0x0) and
     * may print a harmless "memory read failed for 0x0" error — both are
     * expected and do not indicate failure.
     *
     * If LLDB does not produce a stop event after all attempts, the wasi-sdk
     * offer notification is shown since the most common cause is an LLDB
     * build that lacks the wasm process plugin. Without a ready line of the
     * runtime the cause is the runtime, and nothing is offered.
     *
     * @return `true` if the connection was established.
     */
    private fun connectWithRetry(communicator: LldbCommunicator): Boolean {
        val connectCmd = "process connect --plugin wasm connect://$debugHost:$debugPort"

        for (attempt in 1..limits.connectAttempts) {
            if (hasLldbEnded()) return false
            LOG.info("Wasmtime gdbstub connect attempt $attempt/${limits.connectAttempts}: $connectCmd")

            communicator.sendCommand(connectCmd)

            val event = communicator.waitForStopEvent(limits.connectWaitMs)
            // The end of LLDB is an event too, but no connection.
            if (hasLldbEnded()) return false

            if (event != null) {
                LOG.info(
                    "Connected to Wasmtime gdbstub on attempt $attempt (event: $event)"
                )
                markConnectedToDebugServer()
                return true
            }

            // After the first failed attempt try to detect whether the wasm
            // process plugin is absent by probing with a harmless diagnostic
            // command.  When the plugin is missing, LLDB has no process and
            // the output will not contain "process" state info.
            if (attempt == 1) {
                val probe = communicator.sendCommandAndCollectOutput("process status", timeoutMs = 3_000)
                val probeText = probe.joinToString(" ")
                val pluginMissing = probeText.contains("plugin", ignoreCase = true) &&
                    (probeText.contains("invalid", ignoreCase = true) ||
                        probeText.contains("unable", ignoreCase = true) ||
                        probeText.contains("unknown", ignoreCase = true))
                if (pluginMissing) {
                    LOG.warn("Wasmtime gdbstub: LLDB wasm process plugin appears unavailable: $probeText")
                    ApplicationManager.getApplication().invokeLater {
                        WasiSdkOffer.showLldbMissingNotification(session.project)
                    }
                    return false
                }
            }

            LOG.warn("Wasmtime gdbstub connect attempt $attempt: no stop event within timeout")

            if (attempt < limits.connectAttempts) {
                Thread.sleep(limits.connectPauseMs)
            }
        }

        // All attempts exhausted — the most likely cause is a missing wasm plugin.
        if (serverAnnounced) {
            ApplicationManager.getApplication().invokeLater {
                WasiSdkOffer.showLldbMissingNotification(session.project)
            }
        }
        return false
    }

    override fun stop() {
        super.stop()
        // An attached session leaves the runtime running; LLDB detached from it.
        val runtime = wasmtimeProcessHandler ?: return
        if (!runtime.isProcessTerminated) {
            runtime.destroyProcess()
        }
    }

    /** Attached sessions own no runtime process, so stopping them detaches. */
    override val detachOnStop: Boolean
        get() = wasmtimeProcessHandler == null

    /** The `host:port` of the gdbstub this session is connected to. */
    internal val debugEndpoint: String
        get() = "$debugHost:$debugPort"

    companion object {
        private val LOG = Logger.getInstance(WasmtimeGdbDebugProcess::class.java)

        /**
         * Readiness marker printed by wasmtime to stderr/stdout when the
         * gdbstub is listening and ready to accept debugger connections.
         */
        const val READY_MARKER = "Debugger listening on"
    }
}
