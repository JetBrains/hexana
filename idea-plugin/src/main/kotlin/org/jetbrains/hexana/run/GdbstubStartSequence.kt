package org.jetbrains.hexana.run

import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** How the breakpoints of a debug-server session were set before the program started. */
enum class GdbstubStartResult { DONE, TIMED_OUT, UNAVAILABLE }

/**
 * What [GdbstubStartSequence] needs from the debug process. Each `timeLeftMs` returns the rest of the common limit,
 * 0 once it has passed; a step then writes its commands without waiting.
 */
interface GdbstubStartSteps {
    /** `true` once a question to LLDB got no answer in time. */
    val hasTimedOutQuestion: Boolean

    /** `true` if the user has an enabled breakpoint in WAT (virtualized). */
    val hasEnabledBinaryBreakpoint: Boolean

    val isSessionStopped: Boolean

    /** `true` if the program or LLDB has ended. The event loop then ends the session. */
    val hasEnded: Boolean

    /** Sends the line breakpoints and waits for each answer. */
    fun replayLineBreakpoints(timeLeftMs: () -> Long)

    /** Starts the binary breakpoint session in its own pooled task. */
    fun startBinarySession(timeLeftMs: () -> Long): CompletableFuture<GdbstubStartResult>

    /** Sets the screenshot helper's address if there is one, and drains old stop events. */
    fun beforeFirstStopCheck()

    /** Checks the first stop. Returns how to present it, or `null` if the program has to be resumed. */
    fun checkFirstStop(timeLeftMs: () -> Long): (() -> Unit)?

    fun endBinarySession()

    /** Shows [message] as a warning in the debug session. */
    fun warn(message: String)

    fun startEventLoop()

    fun resume()
}

/**
 * Sets all breakpoints of a debug-server session, then resumes the program. All waits together take at most [limitMs];
 * [clockMs] is a monotonic clock. Call [run] on a pooled thread after connecting.
 */
class GdbstubStartSequence(
    private val steps: GdbstubStartSteps,
    private val limitMs: Long = 10_000,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** An exception in a step is logged and does not keep the program from starting. */
    fun run(): GdbstubStartResult {
        val startedAtMs = clockMs()
        val timeLeftMs = { (startedAtMs + limitMs - clockMs()).coerceIn(0, limitMs) }

        attempt("line breakpoints", Unit) { steps.replayLineBreakpoints(timeLeftMs) }
        if (steps.isSessionStopped) return endSession(GdbstubStartResult.DONE)

        val binaryResult = attempt("binary breakpoints", GdbstubStartResult.UNAVAILABLE) {
            val session = steps.startBinarySession(timeLeftMs)
            try {
                session.get(timeLeftMs(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                GdbstubStartResult.TIMED_OUT
            }
        }
        if (steps.isSessionStopped) return endSession(binaryResult)

        attempt("preparing the first stop", Unit) { steps.beforeFirstStopCheck() }
        var isTimedOut = binaryResult == GdbstubStartResult.TIMED_OUT || steps.hasTimedOutQuestion || timeLeftMs() == 0L
        val presentFirstStop = if (isTimedOut) null else attempt("first stop", null) { steps.checkFirstStop(timeLeftMs) }
        isTimedOut = isTimedOut || steps.hasTimedOutQuestion

        val result = if (isTimedOut) GdbstubStartResult.TIMED_OUT else binaryResult
        if (steps.isSessionStopped) return endSession(result)
        if (steps.hasEnded) {
            // There is no program to resume, and nothing was started without its breakpoints.
            steps.startEventLoop()
            return result
        }

        when {
            result == GdbstubStartResult.TIMED_OUT -> steps.warn(TIMED_OUT_MESSAGE)
            result == GdbstubStartResult.UNAVAILABLE && steps.hasEnabledBinaryBreakpoint -> steps.warn(UNAVAILABLE_MESSAGE)
        }
        steps.startEventLoop()
        if (presentFirstStop != null) presentFirstStop() else steps.resume()
        return result
    }

    private fun endSession(result: GdbstubStartResult): GdbstubStartResult {
        steps.endBinarySession()
        return result
    }

    private fun <T> attempt(step: String, onFailure: T, action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        LOG.warn("Debug-server start: $step failed", e)
        onFailure
    }

    private companion object {
        private val LOG = Logger.getInstance(GdbstubStartSequence::class.java)

        const val TIMED_OUT_MESSAGE =
            "Breakpoints were not ready within 10 seconds. The program was started anyway, so some breakpoints may be missed."
        const val UNAVAILABLE_MESSAGE =
            "Breakpoints set in WAT (virtualized) are not active: the module file could not be read."
    }
}
