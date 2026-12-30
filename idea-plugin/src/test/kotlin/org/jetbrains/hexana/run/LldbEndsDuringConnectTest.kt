package org.jetbrains.hexana.run

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.NopProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.xdebugger.XDebugSession
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JPanel

/**
 * An LLDB that passes the check at the start and ends while it connects to the runtime. The debug processes and LLDB's
 * process are real; the session is a recording fake.
 */
class LldbEndsDuringConnectTest : WasmLldbTestCase() {

    fun testWasmtimeReportsAnLldbThatEnds() = assertReportedOnce(WasmEngine.WASMTIME)

    fun testWamrReportsAnLldbThatEnds() = assertReportedOnce(WasmEngine.WAMR)

    /** The runner talks to LLDB before the debug process exists, so LLDB can be gone by then. */
    fun testWasmtimeReportsAnLldbThatHasEndedBefore() = assertReportedOnce(WasmEngine.WASMTIME, Ends.BEFORE_THE_PROCESS)

    fun testWamrReportsAnLldbThatHasEndedBefore() = assertReportedOnce(WasmEngine.WAMR, Ends.BEFORE_THE_PROCESS)

    /** The session can be stopped before it connects, so the message must not wait for the connect. */
    fun testWasmtimeReportsAnLldbThatEndsWhileTheProcessIsBuilt() =
        assertReportedOnce(WasmEngine.WASMTIME, Ends.WHILE_THE_PROCESS_IS_BUILT)

    fun testWamrReportsAnLldbThatEndsWhileTheProcessIsBuilt() = assertReportedOnce(WasmEngine.WAMR, Ends.WHILE_THE_PROCESS_IS_BUILT)

    fun testWasmtimeReportsAnLldbThatEndsBeforeTheSessionIsInitialized() =
        assertReportedOnce(WasmEngine.WASMTIME, Ends.BEFORE_SESSION_INITIALIZED)

    fun testWamrReportsAnLldbThatEndsBeforeTheSessionIsInitialized() =
        assertReportedOnce(WasmEngine.WAMR, Ends.BEFORE_SESSION_INITIALIZED)

    /** The end of LLDB also stops the session. Whoever comes first, the user gets the message. */
    fun testWasmtimeReportsAnLldbThatEndsWithTheSession() = assertReportedOnce(WasmEngine.WASMTIME, stoppedWithLldb = true)

    fun testWamrReportsAnLldbThatEndsWithTheSession() = assertReportedOnce(WasmEngine.WAMR, stoppedWithLldb = true)

    fun testAStopWhileConnectingIsNotReported() {
        for (engine in listOf(WasmEngine.WASMTIME, WasmEngine.WAMR)) {
            assertNotReported(engine, "destroyed") { it.processHandler.destroyProcess() }
            assertNotReported(engine, "detached") { it.processHandler.detachProcess() }
            assertNotReported(engine, "stopped") { it.stop() }
        }
    }

    /** When LLDB ends. */
    private enum class Ends { AT_THE_FIRST_COMMAND, BEFORE_THE_PROCESS, WHILE_THE_PROCESS_IS_BUILT, BEFORE_SESSION_INITIALIZED }

    private fun assertReportedOnce(engine: WasmEngine, ends: Ends = Ends.AT_THE_FIRST_COMMAND, stoppedWithLldb: Boolean = false) =
        assertNoLoggedErrors { checkReportedOnce(engine, ends, stoppedWithLldb) }

    /**
     * Fails if [check] logs an error on any thread. The connect runs on a pooled thread, where nobody reads what a
     * logged error throws.
     */
    private fun assertNoLoggedErrors(check: () -> Unit) {
        val errors = CopyOnWriteArrayList<String>()
        val collector = object : LoggedErrorProcessor() {
            override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<Action> {
                errors += message
                return Action.NONE
            }
        }
        var failure: Throwable? = null
        LoggedErrorProcessor.executeWith<Throwable>(collector) { failure = runCatching(check).exceptionOrNull() }
        // First, because a logged error says more than what it led to.
        assertEquals("logged errors", emptyList<String>(), errors.toList())
        failure?.let { throw it }
    }

    private fun checkReportedOnce(engine: WasmEngine, ends: Ends, stoppedWithLldb: Boolean) {
        val path = script("lldb", "[ \"$1\" = --version ] && exit 0\nread command\nexit 3")
        val connection = Connection(engine, path, ends, stoppedWithLldb)
        try {
            connection.start()
            connection.awaitConnectWithoutEvents()

            // The shortest timeout of a connect attempt is 10 s: the message must not wait for it.
            waitFor("no message about LLDB", 8) { connection.messages.isNotEmpty() }
            connection.finish()
            waitFor("the session goes on without LLDB", 8) {
                // A session that is already stopped is not stopped again.
                connection.process.processHandler.isProcessTerminated && (connection.stopped || stoppedWithLldb)
            }

            val message = "LLDB ended with exit code 3 while connecting to ${engine.displayName}: $path<br>" +
                "See the console of this session for its output."
            assertEquals(listOf(message), connection.messages.toList())
            assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
            if (!stoppedWithLldb) assertTrue("the runtime still runs", connection.runtime.isProcessTerminated)
        } finally {
            connection.close()
        }
    }

    private fun assertNotReported(engine: WasmEngine, how: String, end: (WasmDebugProcess) -> Unit) =
        assertNoLoggedErrors { checkNotReported(engine, how, end) }

    private fun checkNotReported(engine: WasmEngine, how: String, end: (WasmDebugProcess) -> Unit) {
        val asked = File(temporaryDirectory(), "asked")
        val path = script("lldb", "read command\ntouch \"$asked\"\nexec sleep 60")
        val connection = Connection(engine, path)
        try {
            connection.start()
            waitFor("LLDB got no command", 10) { asked.exists() }

            ApplicationManager.getApplication().executeOnPooledThread { end(connection.process) }.get(10, TimeUnit.SECONDS)
            waitFor("LLDB still runs", 10) { connection.lldb.isProcessTerminated }
            connection.finish()

            assertTrue("$engine, $how: the runtime still runs", how != "stopped" || connection.runtime.isProcessTerminated)
            assertEquals("$engine, $how", emptyList<String>(), connection.messages.toList())
            assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
        } finally {
            connection.close()
        }
    }

    private fun waitFor(failure: String, seconds: Int, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching(failure, condition, seconds)

    /** An LLDB process that can end while a listener is added, as if it ended during the construction of the debug process. */
    private class LldbHandler(path: String) : OSProcessHandler(GeneralCommandLine(path)) {
        var endAtNextListener: (() -> Unit)? = null

        override fun addProcessListener(listener: ProcessListener) {
            super.addProcessListener(listener)
            val end = endAtNextListener ?: return
            endAtNextListener = null
            // Listeners are called in the order they were added, so the new one has been told when this one is.
            val told = CountDownLatch(1)
            super.addProcessListener(object : ProcessAdapter() {
                override fun processTerminated(event: ProcessEvent) = told.countDown()
            })
            end()
            check(told.await(10, TimeUnit.SECONDS)) { "LLDB did not end" }
        }
    }

    /** A debug process of [engine] whose LLDB is the script at [path]. */
    private inner class Connection(
        engine: WasmEngine,
        path: String,
        ends: Ends = Ends.AT_THE_FIRST_COMMAND,
        private val stoppedWithLldb: Boolean = false,
    ) {
        val messages = CopyOnWriteArrayList<String>()

        @Volatile
        var stopped = false
            private set

        /** The connect runs on a pooled thread and asks, when it is over, whether the session is stopped. */
        @Volatile
        private var connectReturned = false

        val lldb = LldbHandler(path)
        val runtime = NopProcessHandler().also { it.startNotify() }
        val process: WasmDebugProcess
        private var started = false

        init {
            val communicator = LldbCommunicator(lldb)
            communicator.attachToProcessHandler()
            lldb.startNotify()
            val endLldb = { communicator.sendCommand("settings set target.disable-aslr false") }
            if (ends == Ends.BEFORE_THE_PROCESS) {
                endLldb()
                waitFor("LLDB did not end", 10) { lldb.isProcessTerminated }
            }
            if (ends == Ends.WHILE_THE_PROCESS_IS_BUILT) lldb.endAtNextListener = endLldb
            // The debug process ends the session only after the tab of its console is shown.
            val shownPanel = object : JPanel() {
                override fun isShowing(): Boolean = true
            }
            val console = fake<ExecutionConsole> { name, _ -> if (name == "getComponent") shownPanel else null }
            process = if (engine == WasmEngine.WAMR) {
                WamrDebugProcess(session(), console, lldb, runtime, communicator, "127.0.0.1", 1, lldbPath = path)
            } else {
                WasmtimeGdbDebugProcess(session(), console, lldb, runtime, communicator, "127.0.0.1", 1, null, lldbPath = path)
            }
            process.processHandler.startNotify()
            if (ends == Ends.BEFORE_SESSION_INITIALIZED) {
                endLldb()
                waitFor("LLDB did not end", 10) { lldb.isProcessTerminated }
            }
            // The stop that the end of LLDB asks for comes before the connect.
            if (ends == Ends.WHILE_THE_PROCESS_IS_BUILT || ends == Ends.BEFORE_SESSION_INITIALIZED) {
                waitFor("the session was not stopped", 8) { stopped }
            }
        }

        private fun session(): XDebugSession = fake { name, arguments ->
            when (name) {
                "getProject" -> project
                "isStopped" -> {
                    if (!ApplicationManager.getApplication().isDispatchThread) connectReturned = true
                    stopped || stoppedWithLldb && lldb.isProcessTerminated
                }
                "stop" -> stopSession()
                "reportMessage", "reportError" -> messages += arguments[0] as String
                else -> null
            }
        }

        /** The platform stops the debug process of a session that is stopped. */
        private fun stopSession() {
            if (stopped) return
            stopped = true
            process.stop()
        }

        /** As the platform does, on the EDT. */
        fun start() {
            started = true
            process.sessionInitialized()
        }

        /**
         * Waits for the connect and dispatches no events, so that the stop which the end of LLDB asks for cannot come
         * before the connect has decided what to do.
         */
        fun awaitConnectWithoutEvents() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!connectReturned) {
                check(System.nanoTime() < deadline) { "the connect did not return" }
                Thread.sleep(10)
            }
            Thread.sleep(SETTLE_MS)
        }

        /** Waits until the connect has returned. */
        fun finish() {
            if (!started) return
            waitFor("the connect did not return", 30) { connectReturned }
            // What the connect does after it has asked takes no time.
            Thread.sleep(SETTLE_MS)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }

        fun close() {
            stopped = true
            process.stop()
            lldb.destroyProcess()
            waitFor("the connect did not return", 60) { !started || connectReturned }
        }
    }

    /** An interface whose methods are answered by [answer]; without an answer a boolean is false. */
    private inline fun <reified T> fake(crossinline answer: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, arguments ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments[0]
                "toString" -> "fake ${T::class.java.simpleName}"
                else -> answer(method.name, arguments ?: emptyArray<Any?>())
                    ?: if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as T

    private companion object {
        const val SETTLE_MS = 300L
    }
}
