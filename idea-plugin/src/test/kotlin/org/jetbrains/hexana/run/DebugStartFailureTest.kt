package org.jetbrains.hexana.run

import com.intellij.openapi.util.SystemInfo

/** Debug info that Hexana reads only in part, or not at all, does not stop the start of a debug session. */
class DebugStartFailureTest : DebugStartTestCase() {

    fun testWasmtimeStartsWithDwarf5() = assertWasmtimeIsPrepared("c-dwarf5-O0")

    fun testWasmtimeStartsWithAnUnsupportedForm() = assertWasmtimeIsPrepared("broken/unsupported-form")

    fun testWamrStartsWithDwarf5() = assertWamrIsPrepared("c-dwarf5-O0")

    fun testWamrStartsWithAnUnsupportedForm() = assertWamrIsPrepared("broken/unsupported-form")

    private fun assertWasmtimeIsPrepared(module: String) {
        if (SystemInfo.isWindows) return
        val wasmtime = fakeRuntime(WasmEngine.WASMTIME)
        val configuration = configuration(WasmEngine.WASMTIME, module, wasmtime, silentLldb().path)
        val runner = WasmDebugRunner()
        val environment = environment(configuration, runner)

        val prepared = inBackground { runner.prepareWasmtimeGdbSession(configuration, environment) }

        assertFalse(prepared.wasmtimeHandler.isProcessTerminated)
        assertTrue(wasmtime.isAlive)
    }

    private fun assertWamrIsPrepared(module: String) {
        if (SystemInfo.isWindows) return
        val iwasm = fakeRuntime(WasmEngine.WAMR)
        val configuration = configuration(WasmEngine.WAMR, module, iwasm, silentLldb().path)

        val prepared = inBackground { WasmDebugRunner().prepareWamrSession(configuration) }

        assertFalse(prepared.iwasmHandler.isProcessTerminated)
        assertTrue(iwasm.isAlive)
    }
}
