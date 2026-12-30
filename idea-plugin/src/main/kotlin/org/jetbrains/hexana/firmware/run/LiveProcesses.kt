package org.jetbrains.hexana.firmware.run

import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.openapi.diagnostic.Logger

private val LOG = Logger.getInstance("LiveProcesses")

/** Processes that must not outlive the IDE. */
internal class LiveProcesses {
    private val handlers = LinkedHashSet<ProcessHandler>()
    private var closed = false

    /** Keeps [handler] until [remove]. After [destroyAll] the handler is destroyed at once instead. */
    fun add(handler: ProcessHandler) {
        val late = synchronized(handlers) {
            if (!closed) handlers.add(handler)
            closed
        }
        if (late) destroy(handler)
    }

    fun remove(handler: ProcessHandler) {
        synchronized(handlers) { handlers.remove(handler) }
    }

    operator fun contains(handler: ProcessHandler): Boolean = synchronized(handlers) { handler in handlers }

    /** Closes the set and destroys every handler that still runs. A failure of one handler does not stop the rest. */
    fun destroyAll() {
        val live = synchronized(handlers) {
            closed = true
            handlers.toList().also { handlers.clear() }
        }
        live.forEach(::destroy)
    }

    private fun destroy(handler: ProcessHandler) {
        try {
            if (!handler.isProcessTerminated) handler.destroyProcess()
        } catch (e: Throwable) {
            LOG.warn("Failed to end a process on IDE exit", e)
        }
    }
}

/** The application-wide set. The first access installs the JVM shutdown hook that ends its processes. */
internal val processesEndedOnJvmExit: LiveProcesses by lazy {
    LiveProcesses().also { processes ->
        try {
            Runtime.getRuntime().addShutdownHook(Thread({ processes.destroyAll() }, "Hexana process cleanup"))
        } catch (_: IllegalStateException) {
            // The JVM is already shutting down: close the set, so that every new handler is destroyed at once.
            processes.destroyAll()
        }
    }
}

/** [registerNoOrphan] over a given set: adds [handler] and removes it when its process ends. */
internal fun registerNoOrphan(handler: ProcessHandler, processes: LiveProcesses) {
    handler.addProcessListener(object : ProcessAdapter() {
        override fun processTerminated(event: ProcessEvent) {
            processes.remove(handler)
        }
    })
    processes.add(handler)
    // The process may have ended before the listener was there.
    if (handler.isProcessTerminated) processes.remove(handler)
}
