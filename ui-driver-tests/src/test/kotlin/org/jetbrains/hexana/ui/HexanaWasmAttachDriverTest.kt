package org.jetbrains.hexana.ui

import com.intellij.tools.ide.util.common.logOutput
import org.jetbrains.hexana.ui.framework.HexanaExternalNodeProcess
import org.jetbrains.hexana.ui.framework.attachToProcess
import org.jetbrains.hexana.ui.framework.awaitAttachedWasmSession
import org.jetbrains.hexana.ui.framework.hexanaIde
import org.jetbrains.hexana.ui.framework.stopAttachedSession
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * The basic **Run | Attach to Process…** flow for a WebAssembly process the
 * IDE did not start, with the most portable target: Node.js with
 * `--inspect` on a fixed loopback port, running a module from the test
 * project. It needs only Node.js, so it runs the same on macOS, Linux and
 * Windows.
 *
 * Covers:
 * - the process is offered with Hexana's WebAssembly debugger and attaching
 *   starts a Hexana CDP session;
 * - stopping that session detaches: the process keeps running.
 */
@Tag("hexana")
class HexanaWasmAttachDriverTest {

    @Test
    fun attachesToNodeJsInspectorAndDetachesOnStop() {
        val wasm = Path.of("testData", "projects", HexanaUiDriverTestSupport.projectName, WASM_FILE)
            .toAbsolutePath().normalize()
        HexanaExternalNodeProcess.start(wasm).use { node ->
            hexanaIde(testName = "hexana-wasm-attach-nodejs") {
                attachToProcess(node.pid, inspectorPort = node.port)
                try {
                    val session = awaitAttachedWasmSession()
                    logOutput("Attached to Node.js ${node.pid}: $session")
                } finally {
                    stopAttachedSession()
                }
                // Detaching is asynchronous; give a kill time to show.
                Thread.sleep(3_000)
                assertTrue(node.isAlive, "Expected Node.js ${node.pid} to keep running after the session stopped")
            }
        }
    }

    private companion object {
        const val WASM_FILE = "debug-add.wasm"
    }
}
