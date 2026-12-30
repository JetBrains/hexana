package org.jetbrains.hexana.run.attach

import com.intellij.execution.ExecutionException
import com.intellij.execution.process.ProcessInfo
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.attach.LocalAttachHost
import org.jetbrains.hexana.run.WasmLldbTestCase

/** Attach to Process checks LLDB before a session is made. */
class WasmAttachLldbStartTest : WasmLldbTestCase() {

    fun testAKilledLldbStopsTheAttach() {
        val lldb = installWasiSdk(33, KILLED)
        storage.setActiveVersion(33)
        val step = "It belongs to the chosen wasi-sdk. Choose another version or set an LLDB path in $PAGE."

        for (process in PROCESSES) assertAttachFails(process, *killedLines(lldb).toTypedArray(), step)
        assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
    }

    fun testAKilledLldbOfTheChosenWasiSdkThatIsAlsoTheSettingsPath() {
        val lldb = installWasiSdk(35, KILLED)
        storage.setActiveVersion(35)
        settings.lldbPathInUi = lldb
        val step = "The path is set in $PAGE and belongs to the chosen wasi-sdk 35.0. Clear it and choose another version there."

        for (process in PROCESSES) assertAttachFails(process, *killedLines(lldb).toTypedArray(), step)
    }

    fun testAMissingPathOfTheSettingsGetsNoAdviceToDownload() {
        val missing = "${temporaryDirectory()}/lldb"
        settings.lldbPathInUi = missing

        for (process in PROCESSES) {
            assertAttachFails(
                process,
                "LLDB does not start: $missing",
                "The file does not exist.",
                "The path is set in $PAGE. Correct it there, or clear it.",
            )
        }
        assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
    }

    fun testWithoutAnyLldbTheDownloadIsOffered() {
        removeDefaultLldb()

        for (process in PROCESSES) assertAttachFails(process, NO_LLDB)
        assertEquals(PROCESSES.size, shownTitles().count { it == NOT_FOUND_TITLE })
    }

    private fun assertAttachFails(process: ProcessInfo, vararg lines: String) {
        val debugger = WasmAttachDebuggerProvider()
            .getAvailableDebuggers(project, LocalAttachHost.INSTANCE, process, UserDataHolderBase())
            .single()
        val error = try {
            debugger.attachDebugSession(project, LocalAttachHost.INSTANCE, process)
            null
        } catch (e: ExecutionException) {
            e
        } finally {
            stopSessions()
        }

        assertNotNull("${process.executableName}: the attach went on with an LLDB that does not start", error)
        assertEquals(process.executableName, lines.joinToString("<br>"), error!!.message)
    }

    /** Only a wrong attach opens a session; its editors would fail the leak check of the fixture. */
    private fun stopSessions() {
        val sessions = XDebuggerManager.getInstance(project).debugSessions
        if (sessions.isEmpty()) return
        sessions.forEach { it.stop() }
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            EditorFactory.getInstance().allEditors.forEach(EditorFactory.getInstance()::releaseEditor)
            Thread.sleep(20)
        }
    }

    private companion object {
        /** No process has this id: on Linux the arguments would be read from `/proc`. */
        const val NO_PID = Int.MAX_VALUE

        val PROCESSES = listOf(
            "iwasm" to "-g=127.0.0.1:1 app.wasm",
            "wasmtime" to "run -g 127.0.0.1:1 app.wasm",
        ).map { (name, arguments) -> ProcessInfo(NO_PID, "$name $arguments", name, arguments) }
    }
}
