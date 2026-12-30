package org.jetbrains.hexana.run

import com.intellij.execution.process.BaseProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What a debug start has created so far. If the start fails, all of it is ended. */
internal class DebugLaunch {
    private class Owned(val name: String, val end: () -> Unit)

    private val owned = ArrayDeque<Owned>()

    /** Call it right after the resource was created. [end] must not fail if the resource has already ended. */
    fun own(name: String, end: () -> Unit) {
        synchronized(owned) { owned.addLast(Owned(name, end)) }
    }

    /** Runs [block]. Any failure, also a cancellation, ends everything owned and is passed on. */
    fun <T> guard(block: () -> T): T =
        try {
            block()
        } catch (e: Throwable) {
            end()
            throw e
        }

    /** Ends everything owned, last created first. */
    fun end() {
        while (true) {
            val last = synchronized(owned) { owned.removeLastOrNull() } ?: return
            try {
                last.end()
            } catch (e: Throwable) {
                // The other resources still have to end, and the caller passes on the failure of the start.
                LOG.warn("Failed to end ${last.name} of a debug start", e)
            }
        }
    }

    private companion object {
        val LOG = Logger.getInstance(DebugLaunch::class.java)
    }
}

/** Ends the process, by force if it still runs after 2 seconds. Returns at once. */
internal fun ProcessHandler.endProcess() {
    if (isProcessTerminated) return
    destroyProcess()
    val process = (this as? BaseProcessHandler<*>)?.process ?: return
    AppExecutorUtil.getAppScheduledExecutorService().schedule(
        { if (process.isAlive) process.destroyForcibly() },
        FORCED_END_DELAY_MS,
        TimeUnit.MILLISECONDS,
    )
}

/** Like [CountDownLatch.await], but [checkCancelled] can end the wait at any time with an exception. */
internal fun CountDownLatch.awaitOrCancel(
    timeoutMs: Long,
    checkCancelled: () -> Unit = ProgressManager::checkCanceled,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        checkCancelled()
        val left = deadline - System.nanoTime()
        if (left <= 0) return count == 0L
        if (await(minOf(left, WAIT_STEP_NANOS), TimeUnit.NANOSECONDS)) return true
    }
}

private const val FORCED_END_DELAY_MS = 2_000L
private val WAIT_STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(100)

/** How long a debug start waits for the runtime, and how often LLDB tries to connect. */
internal class DebugStartLimits(
    val readyWaitMs: Long,
    val connectAttempts: Int,
    val connectWaitMs: Long,
    val connectPauseMs: Long,
) {
    companion object {
        val WASMTIME = DebugStartLimits(readyWaitMs = 15_000, connectAttempts = 3, connectWaitMs = 15_000, connectPauseMs = 1_000)
        val WAMR = DebugStartLimits(readyWaitMs = 10_000, connectAttempts = 5, connectWaitMs = 10_000, connectPauseMs = 1_000)
    }
}
