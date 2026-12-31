package org.jetbrains.hexana.run

import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.util.text.StringUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.shared.WasmLineLookup.Reason
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tells the user what became of the line breakpoints of a debug-server session: a mark in the editor, and in [console] the
 * reason if a breakpoint is not set. A location is a file path and a line, 1-based.
 */
internal class LineBreakpointReporter(private val session: XDebugSession, private val console: ExecutionConsole) {

    private data class NotSetLine(val breakpoint: XLineBreakpoint<*>, val location: Pair<String, Int>, val text: String)

    /** The "not set" lines in the console. Guarded by itself. */
    private val notSetLines = HashSet<NotSetLine>()
    private val isWaitExplained = AtomicBoolean()

    fun showSet(breakpoint: XLineBreakpoint<*>, location: Pair<String, Int>) {
        session.setBreakpointVerified(breakpoint)
        val wasNotSet = synchronized(notSetLines) { notSetLines.removeIf { it.breakpoint == breakpoint && it.location == location } }
        if (wasNotSet) print(HexanaBundle.message("wasm.debug.breakpoint.set.now", nameOf(location), lineOf(location)))
    }

    /** With [hasModule] `false`, [reason] does not matter: there is no module file to search in. */
    fun showNotSet(breakpoint: XLineBreakpoint<*>, location: Pair<String, Int>, reason: Reason, hasModule: Boolean) {
        val text = if (hasModule) textOf(reason, nameOf(location)) else HexanaBundle.message("wasm.debug.breakpoint.reason.no.module")
        session.setBreakpointInvalid(breakpoint, HexanaBundle.message("wasm.debug.breakpoint.not.set.tooltip", text))
        printNotSet(breakpoint, location, HexanaBundle.message("wasm.debug.breakpoint.not.set", nameOf(location), lineOf(location), text))
    }

    /** [error] is what LLDB said, empty if it gave no reason. */
    fun showRejected(breakpoint: XLineBreakpoint<*>, location: Pair<String, Int>, error: String) {
        session.setBreakpointInvalid(breakpoint, StringUtil.escapeXmlEntities(error))
        val line = if (error.isBlank()) {
            HexanaBundle.message("wasm.debug.breakpoint.rejected.no.reason", nameOf(location), lineOf(location))
        } else {
            HexanaBundle.message("wasm.debug.breakpoint.rejected", nameOf(location), lineOf(location), error.trim())
        }
        printNotSet(breakpoint, location, line)
    }

    /**
     * Says once per session that new breakpoints wait for the next stop of the program. In a session that is
     * [isAttached], restarting the session would not help, because the program goes on without the debugger. Wasmtime
     * itself has to be restarted.
     */
    fun explainWait(isAttached: Boolean) {
        if (!isWaitExplained.compareAndSet(false, true)) return
        val text = HexanaBundle.message(if (isAttached) "wasm.debug.breakpoint.waits.attached" else "wasm.debug.breakpoint.waits.launched")
        session.reportMessage(text, MessageType.INFO)
        print(text)
    }

    private fun textOf(reason: Reason, fileName: String): String {
        val text = when (reason) {
            Reason.NO_DEBUG_INFO -> HexanaBundle.message("wasm.debug.breakpoint.reason.no.debug.info")
            Reason.UNREADABLE -> HexanaBundle.message("wasm.debug.breakpoint.reason.unreadable")
            Reason.UNCERTAIN_FILE -> HexanaBundle.message("wasm.debug.breakpoint.reason.uncertain.file", fileName)
            Reason.NO_CODE_ON_LINE -> HexanaBundle.message("wasm.debug.breakpoint.reason.no.code")
            Reason.UNCERTAIN_ADDRESS -> HexanaBundle.message("wasm.debug.breakpoint.reason.uncertain.address")
            // These two have no hint: the breakpoint most likely belongs to another module, or there is no single WAT view.
            Reason.FILE_UNKNOWN -> return HexanaBundle.message("wasm.debug.breakpoint.reason.file.unknown")
            Reason.COMPONENT -> return HexanaBundle.message("wasm.debug.breakpoint.reason.component")
        }
        return "$text ${HexanaBundle.message("wasm.debug.breakpoint.wat.hint")}"
    }

    private fun printNotSet(breakpoint: XLineBreakpoint<*>, location: Pair<String, Int>, text: String) {
        if (synchronized(notSetLines) { notSetLines.add(NotSetLine(breakpoint, location, text)) }) print(text)
    }

    private fun print(text: String) {
        (console as? ConsoleView)?.print("$text\n", ConsoleViewContentType.SYSTEM_OUTPUT)
    }

    private fun nameOf(location: Pair<String, Int>): String = location.first.substringAfterLast('/').substringAfterLast('\\')

    /** As a string, because a number would get separators. */
    private fun lineOf(location: Pair<String, Int>): String = location.second.toString()
}
