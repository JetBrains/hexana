package org.jetbrains.hexana.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The failed-composition warning: `ComposeResult.error` is a complete sentence that carries the reason of the tool. */
class WasmComponentComposerErrorTest {

    /** What wasm-tools 1.245.1 prints when the provider does not fit. */
    private val wasmToolsOutput = """
        WARNING: `wasm-tools compose` has been deprecated.

        Please use `wac` instead. You can find more information about `wac` at https://github.com/bytecodealliance/wac.
        error: failed to connect instance `root` to definition component `/work/mismatch.wasm`

        Caused by:
            0: source instance export `x:y/f` is not compatible with target instance import `x:y/f`
    """.trimIndent()

    /** Composes with the tools in [outputs], each of which fails with the given output. */
    private fun errorOf(vararg outputs: Pair<String, String>): String? {
        val byTool = outputs.toMap()
        val result = WasmComponentComposer.compose(
            mainWasmPath = "/work/c.wasm",
            componentDeps = mapOf("x:y/f" to "/work/mismatch.wasm"),
            tempDir = "/tmp",
            processRunner = object : ProcessRunner {
                override fun exec(command: String, args: List<String>): String = byTool.getValue(command)
            },
            toolResolver = object : ToolResolver {
                override fun resolveToolPath(toolName: String): String? = toolName.takeIf { it in byTool }
                override fun fileExists(path: String): Boolean = false
            },
            fileAccess = object : ComposerFileAccess {
                override fun readFile(path: String): ByteArray? = null
            },
        )
        assertFalse(result.composed)
        assertEquals("/work/c.wasm", result.wasmPath)
        return result.error
    }

    @Test
    fun `no tool installed`() {
        assertEquals(
            "No composition tool found. Install 'wasm-tools' (cargo install wasm-tools) or 'wac' (cargo install wac-cli).",
            errorOf(),
        )
    }

    @Test
    fun `reason is the error line and not the deprecation warning`() {
        assertEquals(
            "Could not compose the component with wasm-tools: " +
                "failed to connect instance `root` to definition component `/work/mismatch.wasm`.",
            errorOf("wasm-tools" to wasmToolsOutput),
        )
    }

    @Test
    fun `both tools give their reason`() {
        assertEquals(
            "Could not compose the component with wasm-tools: " +
                "failed to connect instance `root` to definition component `/work/mismatch.wasm`; with wac: no matching imports.",
            errorOf("wasm-tools" to wasmToolsOutput, "wac" to "error: no matching imports"),
        )
    }

    @Test
    fun `output without an error line gives its first line`() {
        assertEquals("Could not compose the component with wac: something broke.", errorOf("wac" to "\nsomething broke\nmore text"))
    }

    @Test
    fun `reason that ends with a full stop gets no second one`() {
        assertEquals("Could not compose the component with wac: something broke.", errorOf("wac" to "error: something broke."))
    }

    @Test
    fun `tool without a reason`() {
        val expected = "Could not compose the component with wac: the tool gave no reason."
        assertEquals(expected, errorOf("wac" to " \n "))
        assertEquals(expected, errorOf("wac" to "WARNING: this tool is old."))
    }

    /** A cut reason ends in an ellipsis without a full stop. */
    @Test
    fun `long reason is cut`() {
        val prefix = "Could not compose the component with wac: "
        val whole = "x".repeat(200)
        assertEquals("$prefix$whole.", errorOf("wac" to "error: $whole"))

        val error = errorOf("wac" to "error: " + "x".repeat(500)).orEmpty()
        assertTrue(error.startsWith(prefix + "x".repeat(190)), error)
        assertTrue(error.endsWith("x…"), error)
        assertTrue(error.length <= prefix.length + 201, "length ${error.length}")
    }
}
