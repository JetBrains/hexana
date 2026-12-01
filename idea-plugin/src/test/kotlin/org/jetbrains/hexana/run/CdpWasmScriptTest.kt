package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase

/**
 * Which `Debugger.scriptParsed` scripts the CDP debugger treats as wasm.
 * Chrome reports `WebAssembly.instantiateStreaming` modules under their fetch
 * URL with `scriptLanguage: "WebAssembly"`; only buffer-compiled modules (and
 * Node.js) get `wasm://` names.
 */
class CdpWasmScriptTest : UsefulTestCase() {

    fun testStreamingCompiledModulesAreWasm() {
        assertTrue(isWasmScript("http://127.0.0.1:8765/wasm/lib.wasm", "WebAssembly"))
        assertTrue(isWasmScript("wasm://wasm/1a2b3c", null))
        assertFalse(isWasmScript("http://127.0.0.1:8765/web/runner.js", "JavaScript"))
        assertFalse(isWasmScript("", null))
    }

    fun testUrlRegexCoversNotYetParsedModules() {
        val regex = Regex(WASM_SCRIPT_URL_REGEX)
        assertTrue(regex.containsMatchIn("wasm://wasm/1a2b3c"))
        assertTrue(regex.containsMatchIn("http://x/lib.wasm"))
        assertTrue(regex.containsMatchIn("http://x/lib.wasm?v=2"))
        assertFalse(regex.containsMatchIn("http://x/runner.js"))
        assertFalse(regex.containsMatchIn("http://x/lib.wasm.js"))
    }

    fun testScriptInfoDefaultsToTheUrlCheck() {
        val info = CdpClient.ScriptInfo("4", "wasm://wasm/1a2b", null, 0, 0, 0, 0)
        assertTrue(info.isWasm)
    }
}
