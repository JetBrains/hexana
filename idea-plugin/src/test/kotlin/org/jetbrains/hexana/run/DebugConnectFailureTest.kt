package org.jetbrains.hexana.run

import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.HexanaBundle

/** The session was started, but LLDB cannot connect to the debug server of the runtime. */
class DebugConnectFailureTest : DebugStartTestCase() {

    /** A runtime without a ready line: LLDB is not the cause, so another LLDB is not offered. */
    fun testSilentWasmtime() = assertSessionEnds(WasmEngine.WASMTIME, announces = false, lldbOffers = 0)

    fun testSilentWamr() = assertSessionEnds(WasmEngine.WAMR, announces = false, lldbOffers = 0)

    fun testReadyWasmtime() = assertSessionEnds(WasmEngine.WASMTIME, announces = true, lldbOffers = 1)

    fun testReadyWamr() = assertSessionEnds(WasmEngine.WAMR, announces = true, lldbOffers = 0)

    fun testWasmtimeWithAnLldbThatEnds() = assertEndsWithLldb(WasmEngine.WASMTIME)

    fun testWamrWithAnLldbThatEnds() = assertEndsWithLldb(WasmEngine.WAMR)

    /** One message, about LLDB, and the runtime is ended. */
    private fun assertEndsWithLldb(engine: WasmEngine) {
        if (SystemInfo.isWindows) return
        val (name, ready) = when (engine) {
            WasmEngine.WAMR -> "iwasm" to "Debug server listening on 127.0.0.1:1"
            else -> "wasmtime" to "Debugger listening on 127.0.0.1:1"
        }
        val runtime = fakeProgram(name, then = "echo '$ready'; exec sleep 600")
        val lldb = fakeProgram(
            "lldb",
            then = "while read -r line; do case \"${'$'}line\" in \"process connect\"*) exit 3 ;; esac; done",
        )

        debug(configuration(engine, "broken/unsupported-form", runtime, lldb.path))

        val session = sessions.single()
        waitFor("the session is stopped") { session.isStopped }
        waitFor("the runtime is dead", seconds = 10) { !runtime.isAlive }
        letEventsPass()
        assertSize(1, sessionErrors)
        assertTrue(sessionErrors.toString(), "LLDB ended with exit code 3" in sessionErrors.single())
        assertEmpty(notifications)
    }

    private fun assertSessionEnds(engine: WasmEngine, announces: Boolean, lldbOffers: Int) {
        if (SystemInfo.isWindows) return
        val runtime = fakeRuntime(engine, announces)
        val limits = DebugStartLimits(readyWaitMs = 500, connectAttempts = 2, connectWaitMs = 300, connectPauseMs = 50)

        debug(configuration(engine, "broken/unsupported-form", runtime, silentLldb().path), WasmDebugRunner(limits))

        val session = sessions.single()
        waitFor("the session is stopped") { session.isStopped }
        waitFor("the runtime is dead", seconds = 10) { !runtime.isAlive }
        letEventsPass()
        assertSize(1, sessionErrors)
        assertTrue(sessionErrors.toString(), "Failed to connect LLDB to the ${NAMES[engine]} debug server" in sessionErrors.single())
        assertEmpty(debugInfoNotifications)
        val offer = HexanaBundle.message("hexana.notification.wasisdk.lldb.missing.title")
        assertEquals(notifications.toString(), lldbOffers, notifications.count { it.startsWith(offer) })
    }

    private companion object {
        val NAMES = mapOf(WasmEngine.WASMTIME to "Wasmtime", WasmEngine.WAMR to "WAMR")
    }
}
