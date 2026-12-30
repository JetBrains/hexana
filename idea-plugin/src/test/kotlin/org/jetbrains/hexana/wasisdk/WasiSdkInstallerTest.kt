package org.jetbrains.hexana.wasisdk

import com.intellij.ide.actions.ShowSettingsUtilImpl
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.project.Project
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.replaceService
import org.jetbrains.hexana.run.LldbStartProblem
import org.jetbrains.hexana.run.WasmLldbTestCase
import org.jetbrains.hexana.run.WasmRuntimeConfigurable
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class WasiSdkInstallerTest : WasmLldbTestCase() {

    // ── check after a download ────────────────────────────────────────────────

    fun testAVersionWhoseLldbStartsBecomesActive() {
        val lldb = installWasiSdk(35)
        val before = File(lldb).readText()
        settings.lldbPathInUi = "/typed/lldb"

        val result = WasiSdkInstaller.registerInstalled(storage, 35, indicator = null)

        assertEquals(WasiSdkInstallResult(35, activated = true, lldbProblem = null), result)
        assertEquals(listOf(35), recordedVersions())
        assertEquals(35, storage.activeVersion())
        assertEquals(before, File(lldb).readText())
        assertEquals("/typed/lldb", settings.lldbPathInUi)
    }

    fun testAVersionWhoseLldbIsKilledIsInstalledButNotActive() {
        installWasiSdk(33)
        storage.recordInstalled(33)
        val lldb = installWasiSdk(35, KILLED)
        val before = File(lldb).readText()
        settings.lldbPathInUi = "/typed/lldb"

        val result = WasiSdkInstaller.registerInstalled(storage, 35, indicator = null)

        assertFalse(result.activated)
        assertEquals(35, result.version)
        assertEquals(lldb, result.lldbProblem?.path)
        assertEquals(137, result.lldbProblem?.exitCode)
        assertEquals(listOf(35, 33), recordedVersions())
        assertEquals(33, storage.activeVersion())
        assertEquals(before, File(lldb).readText())
        assertEquals("/typed/lldb", settings.lldbPathInUi)
    }

    fun testCancelDuringTheCheckKeepsTheVersionAndTheChoice() {
        installWasiSdk(33)
        storage.recordInstalled(33)
        val started = File(temporaryDirectory(), "started")
        installWasiSdk(35, "touch \"$started\"\nexec sleep 60")
        val indicator = ProgressIndicatorBase()
        val check = failureOnPooledThread { WasiSdkInstaller.registerInstalled(storage, 35, indicator) }
        waitForLldb(started, check, 10)
        assertEquals("Checking LLDB of wasi-sdk 35.0…", indicator.text)

        indicator.cancel()

        PlatformTestUtil.waitWithEventsDispatching("the check goes on after Cancel", { check.isDone }, 5)
        assertInstanceOf(check.get(), ProcessCanceledException::class.java)
        assertEquals(listOf(35, 33), recordedVersions())
        assertEquals(33, storage.activeVersion())
    }

    private fun recordedVersions(): List<Int> = storage.readManifest().installed.map { it.version }

    // ── notification after a download ─────────────────────────────────────────

    fun testTheNotificationSaysThatTheNewLldbIsUsed() {
        assertInstallNotification(
            started(33), settingsPath = null,
            "wasi-sdk 33.0 Installed",
            "Wasm debugging now uses its LLDB, unless a run configuration sets its own path.",
        )
    }

    fun testTheNotificationNamesAnotherPathOfTheSettings() {
        val typed = script("lldb", "exit 0")
        assertInstallNotification(
            started(33), settingsPath = typed,
            "wasi-sdk 33.0 Installed",
            "Wasm debugging still uses the LLDB path from the settings: $typed. To use the wasi-sdk, clear that path.",
            OPEN_SETTINGS,
        )
    }

    fun testTheNotificationDoesNotAdviseToClearThePathOfTheNewLldb() {
        assertInstallNotification(
            started(33), settingsPath = installWasiSdk(33),
            "wasi-sdk 33.0 Installed",
            "Wasm debugging uses its LLDB through the LLDB path in the settings, unless a run configuration sets its own path.",
        )
    }

    fun testABareCommandInTheSettingsIsComparedAsTheFileOnPath() {
        installWasiSdkWithCommand(33)
        assertInstallNotification(
            started(33), settingsPath = COMMAND,
            "wasi-sdk 33.0 Installed",
            "Wasm debugging uses its LLDB through the LLDB path in the settings, unless a run configuration sets its own path.",
        )

        installWasiSdk(35)
        for ((command, shownPath) in listOf(COMMAND to commandFile, UNKNOWN_COMMAND to UNKNOWN_COMMAND)) {
            assertInstallNotification(
                started(35), settingsPath = command,
                "wasi-sdk 35.0 Installed",
                "Wasm debugging still uses the LLDB path from the settings: $shownPath. To use the wasi-sdk, clear that path.",
                OPEN_SETTINGS,
            )
        }
    }

    fun testTheWarningAboutABrokenLldb() {
        val lldb = installWasiSdk(35, KILLED)
        val content = "$lldb<br>Exit code 137: the process was killed (signal 9).<br>The choice of wasi-sdk did not change."
        for (typed in listOf(null, script("lldb", "exit 0"))) {
            assertInstallNotification(
                killed(lldb), settingsPath = typed,
                "LLDB of wasi-sdk 35.0 Does Not Start", content,
                DOWNLOAD, OPEN_SETTINGS,
                type = NotificationType.WARNING,
            )
        }
    }

    fun testTheWarningAboutABrokenLldbThatIsAlsoTheSettingsPath() {
        val lldb = installWasiSdk(35, KILLED)
        assertInstallNotification(
            killed(lldb), settingsPath = lldb,
            "LLDB of wasi-sdk 35.0 Does Not Start",
            "$lldb<br>Exit code 137: the process was killed (signal 9).<br>The choice of wasi-sdk did not change.<br>" +
                "The LLDB path in the settings points to this LLDB. Clear it and choose another version.",
            DOWNLOAD, OPEN_SETTINGS,
            type = NotificationType.WARNING,
        )
    }

    fun testACancelledCheckShowsNoNotification() {
        val lldb = installWasiSdk(35)

        WasiSdkInstaller.showInstallNotification(project, WasiSdkInstallResult(35, false, null), lldb)

        assertEmpty(shownTitles())
    }

    private fun started(version: Int) = WasiSdkInstallResult(version, activated = true, lldbProblem = null)

    private fun killed(lldb: String) = WasiSdkInstallResult(35, false, LldbStartProblem(lldb, 137, "", null))

    private fun assertInstallNotification(
        result: WasiSdkInstallResult,
        settingsPath: String?,
        title: String,
        content: String,
        vararg actions: String,
        type: NotificationType = NotificationType.INFORMATION,
    ) {
        settings.lldbPathInUi = settingsPath
        val lldb = storage.installDir(result.version).resolve("bin/lldb").toString()

        WasiSdkInstaller.showInstallNotification(project, result, lldb)

        val notification = shownNotifications().last()
        assertEquals(title, notification.title)
        assertEquals(content, notification.content)
        assertEquals(type, notification.type)
        // None of these actions can write the LLDB path.
        assertEquals(actions.toList(), notification.actions.map { it.templatePresentation.text })
        assertEquals(settingsPath, settings.lldbPathInUi)
    }

    // ── "Open Settings…" ──────────────────────────────────────────────────────

    fun testOpenSettingsAsksForTheWebAssemblyPage() {
        val opened = recordOpenedSettings()

        WasiSdkOffer.showLldbMissingNotification(project)
        openSettingsFrom(shownNotifications().last())
        WasiSdkOffer.showWasiSdkAbsentNotification(project)
        openSettingsFrom(shownNotifications().last())

        assertEquals(List(2) { WasmRuntimeConfigurable::class.java }, opened)
    }

    fun testOpenSettingsOfTheWarningAsksForTheWebAssemblyPage() {
        val opened = recordOpenedSettings()

        val lldb = installWasiSdk(35, KILLED)
        WasiSdkInstaller.showInstallNotification(project, killed(lldb), lldb)
        openSettingsFrom(shownNotifications().last())

        assertEquals(listOf(WasmRuntimeConfigurable::class.java), opened)
    }

    private fun openSettingsFrom(notification: Notification) {
        val action = notification.actions.firstOrNull { it.templatePresentation.text == OPEN_SETTINGS }
            ?: error("no \"$OPEN_SETTINGS\" in \"${notification.title}\"")
        action.actionPerformed(TestActionEvent.createTestEvent(action))
    }

    /** What the settings dialog is asked for: a class, or the name of a page. */
    private fun recordOpenedSettings(): List<Any?> {
        val opened = mutableListOf<Any?>()
        val util = object : ShowSettingsUtilImpl() {
            override fun <T : Configurable?> showSettingsDialog(project: Project?, configurableClass: Class<T>) {
                opened += configurableClass
            }

            override fun showSettingsDialog(project: Project?, nameToSelect: String) {
                opened += nameToSelect
            }
        }
        ApplicationManager.getApplication().replaceService(ShowSettingsUtil::class.java, util, testRootDisposable)
        return opened
    }

    // ── unpacking ─────────────────────────────────────────────────────────────

    fun testUnpackKeepsBytesModeAndLinks() {
        val source = temporaryDirectory().toPath()
        val bin = Files.createDirectories(source.resolve("wasi-sdk-33.0-arm64-macos/bin"))
        val bytes = ByteArray(200_000) { (it * 31 + it / 251).toByte() }
        Files.write(bin.resolve("lldb"), bytes)
        check(bin.resolve("lldb").toFile().setExecutable(true))
        Files.write(bin.resolve("notes.txt"), "text".toByteArray())
        Files.createSymbolicLink(bin.resolve("lldb-link"), Path.of("lldb"))
        val archive = temporaryDirectory().toPath().resolve("sdk.tar.gz")
        tar("-czf", archive.toString(), "-C", source.toString(), "wasi-sdk-33.0-arm64-macos")
        val target = temporaryDirectory().toPath()

        WasiSdkInstaller.unpack(archive, "wasi-sdk-33.0-arm64-macos", target)

        assertEquals(listOf("bin"), target.toFile().list()!!.toList())
        val lldb = target.resolve("bin/lldb")
        assertTrue("bytes", bytes.contentEquals(Files.readAllBytes(lldb)))
        assertTrue("executable", Files.isExecutable(lldb))
        assertFalse("not executable", Files.isExecutable(target.resolve("bin/notes.txt")))
        assertEquals(Path.of("lldb"), Files.readSymbolicLink(target.resolve("bin/lldb-link")))
    }

    private fun tar(vararg arguments: String) {
        val builder = ProcessBuilder("tar", *arguments).inheritIO()
        builder.environment()["COPYFILE_DISABLE"] = "1" // no files with extended attributes on macOS
        val process = builder.start()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "tar failed" }
    }

    private companion object {
        const val DOWNLOAD = "Download wasi-sdk…"
        const val OPEN_SETTINGS = "Open Settings…"
    }
}
