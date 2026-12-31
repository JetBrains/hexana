package org.jetbrains.hexana.run.attach

import com.intellij.execution.ExecutionException
import com.intellij.execution.process.ProcessInfo
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.xdebugger.attach.LocalAttachHost
import org.jetbrains.hexana.run.DebugStartTestCase
import org.jetbrains.hexana.run.FakeCdpTarget
import org.jetbrains.hexana.run.WasmDebugFixtures
import org.jetbrains.hexana.run.WasmRuntimeSettings
import java.util.Base64

/** Attach to Process with a module whose debug info has a form that Hexana does not know. The target is never ended. */
class AttachWithIncompleteDebugInfoTest : DebugStartTestCase() {

    private var configuredLldb: String? = null
    private val processes = mutableListOf<Process>()

    override fun setUp() {
        super.setUp()
        configuredLldb = WasmRuntimeSettings.getInstance().lldbPathInUi
    }

    override fun tearDown() {
        try {
            WasmRuntimeSettings.getInstance().lldbPathInUi = configuredLldb
            processes.forEach { it.destroyForcibly() }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testWasmtime() = assertAttached("wasmtime", "run", "-g", "127.0.0.1:1", MODULE)

    fun testWamr() = assertAttached("iwasm", "-g=127.0.0.1:1", MODULE)

    fun testWasmtimeWithIntactModule() {
        if (SystemInfo.isWindows) return
        WasmRuntimeSettings.getInstance().lldbPathInUi = connectingLldb().path
        attach(target("wasmtime"), "wasmtime", "run", "-g", "127.0.0.1:1", WasmDebugFixtures.file("c-dwarf5-O0").canonicalPath)
        waitFor("LLDB is asked to connect") { isLldbAskedToConnect }
        letEventsPass()
        assertEmpty(debugInfoNotifications)
    }

    /** Hexana finds no module file, so it reads the module from the target. */
    fun testNodeWithoutAModuleFile() {
        if (SystemInfo.isWindows) return
        val module = Base64.getEncoder().encodeToString(WasmDebugFixtures.bytes("broken/unsupported-form"))
        FakeCdpTarget { method, _ ->
            when (method) {
                "Debugger.enable" -> {
                    send("Debugger.scriptParsed", mapOf("scriptId" to "1", "url" to "wasm://wasm/1", "scriptLanguage" to "WebAssembly"))
                    emptyMap()
                }
                "Debugger.getScriptSource" -> mapOf("scriptSource" to "", "bytecode" to module)
                else -> emptyMap()
            }
        }.use {
            val node = target("node")
            // On Linux, Attach reads the arguments from `/proc/<pid>`. For a script they start with its path, where Node.js
            // options end. With a pid that nobody has, the arguments come from the process list, as on macOS.
            attach(node, "node", "--inspect=127.0.0.1:${it.port}", "app.js", pid = NO_PID)
            assertOneNotice("Debug info of the attached module is incomplete: ")
            sessions.single().stop()
            assertStaysAlive(node)
        }
    }

    fun testLldbThatDoesNotExist() {
        if (SystemInfo.isWindows) return
        WasmRuntimeSettings.getInstance().lldbPathInUi = newFile("no-lldb").path
        val wasmtime = target("wasmtime")
        val failure = runCatching { attach(wasmtime, "wasmtime", "run", "-g", "127.0.0.1:1", MODULE) }.exceptionOrNull()
        assertTrue("the error is passed on: $failure", failure is ExecutionException)
        assertStaysAlive(wasmtime)
        assertEmpty(debugInfoNotifications)
    }

    fun testLldbThatExits() {
        if (SystemInfo.isWindows) return
        WasmRuntimeSettings.getInstance().lldbPathInUi = fakeProgram("lldb", then = "exit 1").path
        val wasmtime = target("wasmtime")
        attach(wasmtime, "wasmtime", "run", "-g", "127.0.0.1:1", MODULE)
        val session = sessions.single()
        waitFor("the session is stopped") { session.isStopped }
        assertStaysAlive(wasmtime)
        assertSize(1, sessionErrors)
        assertEmpty(debugInfoNotifications)
    }

    private fun assertAttached(name: String, vararg arguments: String) {
        if (SystemInfo.isWindows) return
        WasmRuntimeSettings.getInstance().lldbPathInUi = connectingLldb().path
        val runtime = target(name)
        attach(runtime, name, *arguments)
        assertOneNotice("Debug info of unsupported-form.wasm is incomplete: ")
        sessions.single().stop()
        assertStaysAlive(runtime)
    }

    /** A running process. On Linux, its command line in `/proc` starts with the shell and the path of the script. */
    private fun target(name: String): FakeProgram = fakeProgram(name, then = "while :; do sleep 1; done")

    private fun attach(program: FakeProgram, name: String, vararg arguments: String, pid: Int? = null) {
        processes += ProcessBuilder(program.path, *arguments).redirectErrorStream(true).start()
        waitFor("$name runs") { program.isAlive }
        val line = arguments.joinToString(" ") { if (' ' in it) "\"$it\"" else it }
        val process = ProcessInfo(pid ?: program.pid!!.toInt(), "$name $line", name, line)
        val debugger = WasmAttachDebuggerProvider()
            .getAvailableDebuggers(project, LocalAttachHost.INSTANCE, process, UserDataHolderBase()).single()
        debugger.attachDebugSession(project, LocalAttachHost.INSTANCE, process)
    }

    private fun assertOneNotice(start: String) {
        waitFor("a message about the debug info") { debugInfoNotifications.isNotEmpty() }
        letEventsPass()
        assertSize(1, debugInfoNotifications)
        assertTrue(debugInfoNotifications.single(), debugInfoNotifications.single().startsWith(start))
    }

    private fun assertStaysAlive(program: FakeProgram) {
        letEventsPass()
        assertTrue("the target still runs", program.isAlive)
    }

    private companion object {
        /** No process has this id. */
        const val NO_PID = Int.MAX_VALUE

        val MODULE: String = WasmDebugFixtures.file("broken/unsupported-form").canonicalPath
    }
}
