package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.openapi.util.SystemInfo

/** A debug start that fails or is cancelled after the runtime was launched ends the runtime. */
class DebugLaunchTest : DebugStartTestCase() {

    fun testWasmtimeEndsWhenLldbCannotBeStarted() = assertEndsWhenLldbCannotBeStarted(WasmEngine.WASMTIME)

    fun testWamrEndsWhenLldbCannotBeStarted() = assertEndsWhenLldbCannotBeStarted(WasmEngine.WAMR)

    fun testNodeEndsWithoutADebugUrl() {
        if (SystemInfo.isWindows) return
        val node = fakeProgram("node")
        assertEnds(node, configuration(WasmEngine.NODE_JS, MODULE, node), "Timed out waiting for Node.js debug WebSocket URL")
    }

    fun testWasmtimeEndsAfterCancel() = assertEndsAfterCancel(WasmEngine.WASMTIME) { fakeRuntime(WasmEngine.WASMTIME, announces = false) }

    fun testWamrEndsAfterCancel() = assertEndsAfterCancel(WasmEngine.WAMR) { fakeRuntime(WasmEngine.WAMR, announces = false) }

    fun testNodeEndsAfterCancel() = assertEndsAfterCancel(WasmEngine.NODE_JS) { fakeProgram("node") }

    /** LLDB passes the check and is gone when the session starts it: the runtime removes it. */
    private fun assertEndsWhenLldbCannotBeStarted(engine: WasmEngine) {
        if (SystemInfo.isWindows) return
        val lldb = silentLldb().path
        val (name, ready) = when (engine) {
            WasmEngine.WAMR -> "iwasm" to "Debug server listening on 127.0.0.1:1"
            else -> "wasmtime" to "Debugger listening on 127.0.0.1:1"
        }
        val runtime = fakeProgram(name, then = "rm '$lldb'; echo '$ready'; exec sleep 600")
        assertEnds(runtime, configuration(engine, MODULE, runtime, lldb), lldb)
    }

    private fun assertEnds(runtime: FakeProgram, configuration: WasmRunConfiguration, reason: String) {
        val failure = runCatching { debug(configuration) }.exceptionOrNull()
        assertTrue("the original error is passed on: $failure", failure is ExecutionException && reason in failure.message.orEmpty())
        assertNotNull("the runtime was started", runtime.pid)
        waitFor("the runtime is dead", seconds = 10) { !runtime.isAlive }
        assertEmpty(debugInfoNotifications)
    }

    private fun assertEndsAfterCancel(engine: WasmEngine, runtime: () -> FakeProgram) {
        if (SystemInfo.isWindows) return
        val program = runtime()
        assertCancelEnds(program) { debug(configuration(engine, MODULE, program, silentLldb().path)) }
        assertEmpty(debugInfoNotifications)
    }

    private companion object {
        const val MODULE = "broken/unsupported-form"
    }
}
