package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.testFramework.PlatformTestUtil
import java.io.File
import org.junit.Assert.assertThrows as assertFailsAndReturn

/** A debug start with an LLDB that does not start ends before the runtime is launched. */
class WasmDebugRunnerLldbStartTest : WasmLldbTestCase() {

    fun testWasmtimeIsNotLaunchedWithAKilledLldb() = assertRejected(WasmEngine.WASMTIME, KILLED, ::killedLines)

    fun testWamrIsNotLaunchedWithAKilledLldb() = assertRejected(WasmEngine.WAMR, KILLED, ::killedLines)

    fun testWasmtimeIsNotLaunchedWithAFailingLldb() = assertRejected(WasmEngine.WASMTIME, "exit 3", ::failedLines)

    fun testWamrIsNotLaunchedWithAFailingLldb() = assertRejected(WasmEngine.WAMR, "exit 3", ::failedLines)

    /** The runtime of these tests ends at once, so a launch is seen in its calls. */
    fun testAWorkingLldbDoesNotStopTheStart() {
        for (engine in ENGINES) {
            val runtime = runtime(engine)

            assertFailsAndReturn(ExecutionException::class.java) { prepare(configuration(engine, runtime)) }

            assertEquals("$engine was launched", 2, callsOf(runtime).size)
        }
    }

    fun testAMissingPathOfTheRunConfigurationGetsNoAdviceToDownload() {
        val missing = "${temporaryDirectory()}/lldb"
        for (engine in ENGINES) {
            assertStartFails(
                engine,
                lldbOfConfiguration = missing,
                "LLDB does not start: $missing",
                "The file does not exist.",
                "The path is set in the run configuration. Correct it there, or clear it to use the LLDB from the settings.",
            )
        }
        assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
    }

    fun testAMissingPathOfTheSettingsGetsNoAdviceToDownload() {
        val missing = "${temporaryDirectory()}/lldb"
        settings.lldbPathInUi = missing
        for (engine in ENGINES) {
            assertStartFails(
                engine,
                lldbOfConfiguration = "",
                "LLDB does not start: $missing",
                "The file does not exist.",
                "The path is set in $PAGE. Correct it there, or clear it.",
            )
        }
        assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
    }

    fun testWithoutAnyLldbTheDownloadIsOffered() {
        removeDefaultLldb()
        for ((index, engine) in ENGINES.withIndex()) {
            assertStartFails(engine, lldbOfConfiguration = "", NO_LLDB)
            assertEquals("warnings", index + 1, shownTitles().count { it == NOT_FOUND_TITLE })
        }
    }

    fun testAKilledLldbOfTheChosenWasiSdkThatIsAlsoTheSettingsPath() {
        val lldb = installWasiSdk(35, KILLED)
        storage.setActiveVersion(35)
        settings.lldbPathInUi = lldb
        val step = "The path is set in $PAGE and belongs to the chosen wasi-sdk 35.0. Clear it and choose another version there."

        for (engine in ENGINES) assertStartFails(engine, lldbOfConfiguration = "", *killedLines(lldb).toTypedArray(), step)
    }

    fun testAKilledLldbOfTheChosenWasiSdkThatIsAlsoThePathOfTheRunConfiguration() {
        val lldb = installWasiSdk(35, KILLED)
        storage.setActiveVersion(35)
        val step = "The path is set in the run configuration, and the settings lead to the same LLDB. " +
            "Set another path in the run configuration."

        for (engine in ENGINES) {
            settings.lldbPathInUi = null
            assertStartFails(engine, lldbOfConfiguration = lldb, *killedLines(lldb).toTypedArray(), step)
            settings.lldbPathInUi = lldb
            assertStartFails(engine, lldbOfConfiguration = lldb, *killedLines(lldb).toTypedArray(), step)
        }
    }

    fun testABareCommandThatIsTheLldbOfTheChosenWasiSdk() {
        installWasiSdkWithCommand(35)
        storage.setActiveVersion(35)

        assertBareCommandFails(
            "The path is set in $PAGE and belongs to the chosen wasi-sdk 35.0. Clear it and choose another version there.",
        )
    }

    fun testABareCommandThatIsAnotherLldb() {
        installWasiSdk(35)
        storage.setActiveVersion(35)

        assertBareCommandFails("The path is set in $PAGE. Correct it there, or clear it.")
    }

    fun testABareCommandThatIsNotOnPathStaysAsTyped() {
        installWasiSdk(35)
        storage.setActiveVersion(35)
        settings.lldbPathInUi = UNKNOWN_COMMAND

        for (engine in ENGINES) {
            assertStartFails(
                engine,
                lldbOfConfiguration = "",
                "LLDB does not start: $UNKNOWN_COMMAND",
                "The command was not found on PATH.",
                "The path is set in $PAGE. Correct it there, or clear it.",
            )
        }
    }

    /** Between these lines stands the output of the command, if it has any. */
    private fun assertBareCommandFails(step: String) {
        settings.lldbPathInUi = COMMAND
        for (engine in ENGINES) {
            val configuration = configuration(engine, runtime(engine))

            val error = assertFailsAndReturn(ExecutionException::class.java) { prepare(configuration) }

            val lines = error.message!!.split("<br>")
            assertEquals(engine.name, listOf("LLDB does not start: $commandFile", "Exit code 1.", step), lines.take(2) + lines.last())
        }
    }

    fun testCancelDuringTheCheckOfWasmtime() = assertCancelled(WasmEngine.WASMTIME)

    fun testCancelDuringTheCheckOfWamr() = assertCancelled(WasmEngine.WAMR)

    private fun assertRejected(engine: WasmEngine, lldb: String, lines: (String) -> List<String>) {
        val path = installWasiSdk(33, lldb)
        storage.setActiveVersion(33)
        val step = "It belongs to the chosen wasi-sdk. Choose another version or set an LLDB path in $PAGE."

        assertStartFails(engine, lldbOfConfiguration = "", *lines(path).toTypedArray(), step)
        assertDoesntContain(shownTitles(), NOT_FOUND_TITLE)
    }

    private fun assertStartFails(engine: WasmEngine, lldbOfConfiguration: String, vararg lines: String) {
        val runtime = runtime(engine)
        val configuration = configuration(engine, runtime, lldbOfConfiguration)

        val error = assertFailsAndReturn(ExecutionException::class.java) { prepare(configuration) }

        assertEquals(engine.name, lines.joinToString("<br>"), error.message)
        assertEquals("$engine must not be launched", listOf(helpCallOf(engine)), callsOf(runtime))
    }

    private fun assertCancelled(engine: WasmEngine) {
        val started = File(temporaryDirectory(), "started")
        val lldb = script("lldb", "touch \"$started\"\nexec sleep 60")
        val runtime = runtime(engine)
        val configuration = configuration(engine, runtime, lldb)
        val indicator = ProgressIndicatorBase()
        val start = failureOnPooledThread {
            ProgressManager.getInstance().runProcess({ prepare(configuration) }, indicator)
        }
        waitForLldb(started, start, 15)

        indicator.cancel()

        PlatformTestUtil.waitWithEventsDispatching("the start goes on after Cancel", { start.isDone }, 5)
        assertInstanceOf(start.get(), ProcessCanceledException::class.java)
        assertEquals("$engine must not be launched", listOf(helpCallOf(engine)), callsOf(runtime))
    }

    private fun failedLines(path: String): List<String> = listOf("LLDB does not start: $path", "Exit code 3.")

    private companion object {
        val ENGINES = listOf(WasmEngine.WASMTIME, WasmEngine.WAMR)
    }
}
