package org.jetbrains.hexana.run

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.testFramework.PlatformTestUtil
import java.io.File
import java.nio.file.Files

class LldbStartCheckTest : WasmLldbTestCase() {

    fun testAKilledLldbIsReportedWithItsSignal() {
        val path = script("lldb", KILLED)

        val problem = problemOf(path)

        assertEquals(path, problem.path)
        assertEquals(137, problem.exitCode)
        assertEquals(killedLines(path) + FOUND_HERE, problem.describe(ResolvedLldb(path, LldbSource.DEFAULT), null))
    }

    fun testExitCodeAndOutputAreShownEscaped() {
        val path = script("lldb", "echo '<error> & text'\nexit 3")

        val problem = problemOf(path)

        assertEquals(3, problem.exitCode)
        assertEquals(
            "LLDB does not start: $path<br>Exit code 3.<br>&lt;error&gt; &amp; text<br>$FOUND_HERE",
            toNotificationContent(problem.describe(ResolvedLldb(path, LldbSource.DEFAULT), null)),
        )
    }

    fun testOutputOnStandardErrorIsShown() {
        val path = script("lldb", "echo 'dyld: no library' >&2\nexit 1")

        val lines = problemOf(path).describe(ResolvedLldb(path, LldbSource.DEFAULT), null)

        assertTrue(lines.toString(), "dyld: no library" in lines)
    }

    fun testCode255IsNotCalledASignal() {
        val path = script("lldb", "exit 255")

        val lines = problemOf(path).describe(ResolvedLldb(path, LldbSource.DEFAULT), null)

        assertEquals(listOf("LLDB does not start: $path", "Exit code 255.", FOUND_HERE), lines)
    }

    fun testLongOutputIsCutToTenLines() {
        val path = script("lldb", "for i in 1 2 3 4 5 6 7 8 9 10 11 12; do echo \"row \$i.\"; done\nexit 3")

        val content = toNotificationContent(problemOf(path).describe(ResolvedLldb(path, LldbSource.DEFAULT), null))

        assertEquals(content, 10, content.split("<br>").count { it.startsWith("row ") })
    }

    fun testAMissingFileIsNamed() {
        val path = "${temporaryDirectory()}/lldb"

        val problem = problemOf(path)

        assertNull(problem.exitCode)
        assertEquals("The file does not exist.", problem.describe(ResolvedLldb(path, LldbSource.SETTINGS), null)[1])
    }

    fun testACommandThatIsNotOnPathIsNamed() {
        val problem = problemOf("hexana-no-such-lldb")

        assertNull(problem.exitCode)
        val lldb = ResolvedLldb("hexana-no-such-lldb", LldbSource.SETTINGS)
        assertEquals("The command was not found on PATH.", problem.describe(lldb, null)[1])
    }

    fun testAnotherReasonOfTheSystemIsShown() {
        val path = script("lldb", "exit 0")
        check(File(path).setExecutable(false))

        val problem = problemOf(path)

        assertNull(problem.exitCode)
        val reason = problem.describe(ResolvedLldb(path, LldbSource.SETTINGS), null)[1]
        assertTrue(reason, reason.isNotBlank() && reason != "The file does not exist.")
    }

    fun testAnLldbThatStartsIsNoProblem() {
        assertNull(findLldbStartProblem(script("lldb", "echo 'lldb version 22'\nexit 0"), indicator = null))
    }

    fun testASlowLldbIsNoProblem() {
        assertNull(findLldbStartProblem(script("lldb", "exec sleep 5"), indicator = null, timeoutMs = 300))
    }

    fun testTheNextStepLeadsAwayFromTheBrokenLldb() {
        val other = ResolvedLldb("/other/lldb", LldbSource.DEFAULT)
        val none = ResolvedLldb("lldb", LldbSource.NOT_FOUND)
        val sameSdk = ResolvedLldb(BROKEN, LldbSource.WASI_SDK, 35)
        val sameDefault = ResolvedLldb(BROKEN, LldbSource.DEFAULT)

        val inConfiguration = ResolvedLldb(BROKEN, LldbSource.RUN_CONFIGURATION)
        for (cleared in listOf(other, none)) {
            assertNextStep(
                "The path is set in the run configuration. Correct it there, or clear it to use the LLDB from the settings.",
                inConfiguration, cleared,
            )
        }
        for (cleared in listOf(sameSdk, sameDefault, ResolvedLldb(BROKEN, LldbSource.SETTINGS))) {
            assertNextStep(
                "The path is set in the run configuration, and the settings lead to the same LLDB. " +
                    "Set another path in the run configuration.",
                inConfiguration, cleared,
            )
        }

        val inSettings = ResolvedLldb(BROKEN, LldbSource.SETTINGS)
        for (cleared in listOf(other, none)) {
            assertNextStep("The path is set in $PAGE. Correct it there, or clear it.", inSettings, cleared)
        }
        assertNextStep(
            "The path is set in $PAGE and belongs to the chosen wasi-sdk 35.0. Clear it and choose another version there.",
            inSettings, sameSdk,
        )
        assertNextStep(
            "The path is set in $PAGE. Set another path there, or clear it and download a wasi-sdk.",
            inSettings, sameDefault,
        )

        assertNextStep(
            "It belongs to the chosen wasi-sdk. Choose another version or set an LLDB path in $PAGE.",
            ResolvedLldb(BROKEN, LldbSource.WASI_SDK, 35), null,
        )
        assertNextStep(FOUND_HERE, ResolvedLldb(BROKEN, LldbSource.DEFAULT), null)
        assertNextStep("Download a wasi-sdk or set an LLDB path in $PAGE.", ResolvedLldb(BROKEN, LldbSource.NOT_FOUND), null)
    }

    fun testALinkToTheChosenWasiSdkCountsAsTheSameLldb() {
        val lldb = installWasiSdk(35, KILLED)
        val link = File(temporaryDirectory(), "lldb").toPath()
        Files.createSymbolicLink(link, File(lldb).toPath())

        val lines = LldbStartProblem(link.toString(), 137, "", null)
            .describe(ResolvedLldb(link.toString(), LldbSource.SETTINGS), ResolvedLldb(lldb, LldbSource.WASI_SDK, 35))

        assertEquals(
            "The path is set in $PAGE and belongs to the chosen wasi-sdk 35.0. Clear it and choose another version there.",
            lines.last(),
        )
    }

    fun testWithoutAnyLldbThereIsOneText() {
        val lldb = ResolvedLldb("hexana-no-such-lldb", LldbSource.NOT_FOUND)

        assertEquals(listOf(NO_LLDB), problemOf(lldb.path).describe(lldb, null))
    }

    fun testCancelEndsTheCheckAndTheProcess() {
        val pidFile = File(temporaryDirectory(), "pid")
        val path = script("lldb", "echo $$ > \"$pidFile.part\"\nmv \"$pidFile.part\" \"$pidFile\"\nexec sleep 60")
        val indicator = ProgressIndicatorBase()
        val check = failureOnPooledThread { findLldbStartProblem(path, indicator) }
        waitForLldb(pidFile, check, 10)
        assertEquals("Checking LLDB…", indicator.text)

        indicator.cancel()

        PlatformTestUtil.waitWithEventsDispatching("the check goes on after Cancel", { check.isDone }, 5)
        assertInstanceOf(check.get(), ProcessCanceledException::class.java)
        val pid = pidFile.readText().trim().toLong()
        PlatformTestUtil.waitWithEventsDispatching(
            "LLDB still runs",
            { !ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
            5,
        )
    }

    private fun problemOf(path: String): LldbStartProblem =
        findLldbStartProblem(path, indicator = null) ?: error("no problem was found for $path")

    private fun assertNextStep(expected: String, lldb: ResolvedLldb, afterClearing: ResolvedLldb?) {
        val lines = LldbStartProblem(lldb.path, 3, "", null).describe(lldb, afterClearing)
        assertEquals(listOf("LLDB does not start: ${lldb.path}", "Exit code 3.", expected), lines)
    }

    private companion object {
        const val BROKEN = "/broken/lldb"
        const val FOUND_HERE = "It was found on this computer. Download a wasi-sdk or set an LLDB path in $PAGE."
    }
}
