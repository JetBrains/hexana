package org.jetbrains.hexana.wasisdk

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.util.io.Decompressor
import com.intellij.util.io.HttpRequests
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.run.LldbSource
import org.jetbrains.hexana.run.LldbStartProblem
import org.jetbrains.hexana.run.WasmRuntimeSettings
import org.jetbrains.hexana.run.describeEnd
import org.jetbrains.hexana.run.escapeMarkup
import org.jetbrains.hexana.run.findLldbStartProblem
import org.jetbrains.hexana.run.isSameLldb
import org.jetbrains.hexana.run.toNotificationContent
import org.jetbrains.hexana.shared.WasiSdkReleases
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists

/** What a download led to. Not activated and no problem: the user cancelled the check. */
internal data class WasiSdkInstallResult(val version: Int, val activated: Boolean, val lldbProblem: LldbStartProblem?)

/**
 * Downloads and installs a wasi-sdk version into [WasiSdkStorage.root].
 *
 * Each install runs as a [Task.Backgroundable] so it never blocks the EDT.
 * An installed version becomes the active one only if its LLDB starts. The LLDB path
 * of the settings is never written, and it wins over the active version.
 */
object WasiSdkInstaller {

    private val LOG = Logger.getInstance(WasiSdkInstaller::class.java)

    /**
     * Starts a background install of [release].
     *
     * @param project the project context for the progress task (may be null for app-level)
     * @param release the release to install
     * @param onInstalled called on the EDT once the version is installed, also if the check of its LLDB was cancelled
     */
    internal fun install(
        project: Project?,
        release: WasiSdkReleasesClient.AvailableRelease,
        onInstalled: (WasiSdkInstallResult) -> Unit = {},
    ) {
        val storage = WasiSdkStorage.getInstance()
        ProgressManager.getInstance().run(
            object : Task.Backgroundable(
                project,
                "Downloading wasi-sdk ${release.version}",
                true,
            ) {
                /** Null until the files are in place. */
                @Volatile
                private var result: WasiSdkInstallResult? = null

                override fun run(indicator: ProgressIndicator) {
                    doInstall(storage, release, indicator) { result = it }
                    result?.let { showInstallNotification(project, it, lldbPath(storage, it.version)) }
                }

                override fun onSuccess() {
                    result?.let(onInstalled)
                }

                override fun onCancel() {
                    result?.let(onInstalled)
                }

                override fun onThrowable(error: Throwable) {
                    if (error is ProcessCanceledException) return
                    LOG.warn("wasi-sdk install failed: ${error.message}", error)
                    WasiSdkOffer.notify(
                        project,
                        "wasi-sdk install failed: ${error.message}",
                        NotificationType.ERROR,
                    )
                }
            },
        )
    }

    /**
     * Throws on failure. [onResult] is called when the files are in place, then again after the check of LLDB.
     */
    private fun doInstall(
        storage: WasiSdkStorage,
        release: WasiSdkReleasesClient.AvailableRelease,
        indicator: ProgressIndicator,
        onResult: (WasiSdkInstallResult) -> Unit,
    ) {
        storage.sweepTmp()

        val lock = storage.acquireLock()
            ?: throw IOException("Another wasi-sdk install is already in progress")

        val tempFile = storage.downloadTempFile(release.version)
        val stagingDir = storage.stagingDir(release.version)
        val targetDir = storage.installDir(release.version)

        try {
            indicator.isIndeterminate = false

            // Step 1: download
            indicator.text = "Downloading wasi-sdk ${release.version}..."
            indicator.fraction = 0.0
            HttpRequests.request(release.downloadUrl).saveToFile(tempFile, indicator)
            indicator.fraction = 0.5

            // Step 2: verify sha256
            val expectedSha256 = release.sha256
            if (expectedSha256 != null) {
                indicator.text = "Verifying wasi-sdk ${release.version}..."
                val actual = sha256Hex(tempFile)
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    throw IOException(
                        "SHA-256 mismatch for wasi-sdk ${release.version}: " +
                            "expected $expectedSha256, got $actual",
                    )
                }
            }
            indicator.fraction = 0.6

            // Step 3: extract into staging
            indicator.text = "Extracting wasi-sdk ${release.version}..."
            stagingDir.toFile().deleteRecursively()
            Files.createDirectories(stagingDir)
            val topDir = WasiSdkReleases.archiveTopLevelDir(
                release.version,
                storage.currentOs(),
                storage.currentArch(),
            )
            unpack(tempFile, topDir, stagingDir)
            indicator.fraction = 0.9

            // Step 4: validate lldb binary in staging
            val lldbInStaging = stagingDir.resolve(WasiSdkReleases.lldbRelativePath(storage.currentOs()))
            if (!lldbInStaging.exists()) {
                throw IOException("lldb binary not found after extraction: $lldbInStaging")
            }

            // Step 5: atomic move staging -> target
            indicator.text = "Installing wasi-sdk ${release.version}..."
            targetDir.toFile().deleteRecursively()
            Files.move(stagingDir, targetDir, StandardCopyOption.ATOMIC_MOVE)
            indicator.fraction = 1.0

            // Step 6: update manifest and check LLDB (does NOT touch lldbPath setting)
            onResult(WasiSdkInstallResult(release.version, activated = false, lldbProblem = null))
            onResult(registerInstalled(storage, release.version, indicator))
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            // Clean up on failure; keep previous state intact
            stagingDir.toFile().deleteRecursively()
            throw e
        } finally {
            tempFile.deleteIfExists()
            storage.releaseLock(lock)
        }
    }

    /** Unpacks the `.tar.gz` [archive] into [target], without its top folder [topDir]. */
    internal fun unpack(archive: Path, topDir: String, target: Path) {
        Decompressor.Tar(archive)
            .removePrefixPath(topDir)
            .extract(target)
    }

    /** Records [version], whose files are in place, and makes it active if its LLDB starts. */
    internal fun registerInstalled(
        storage: WasiSdkStorage,
        version: Int,
        indicator: ProgressIndicator?,
    ): WasiSdkInstallResult {
        storage.recordInstalled(version, activate = false)
        val problem = findLldbStartProblem(
            lldbPath(storage, version),
            indicator,
            stepText = HexanaBundle.message("hexana.wasisdk.checking.lldb", version.toString()),
        )
        if (problem == null) storage.setActiveVersion(version)
        return WasiSdkInstallResult(version, activated = problem == null, problem)
    }

    private fun lldbPath(storage: WasiSdkStorage, version: Int): String =
        storage.installDir(version).resolve(WasiSdkReleases.lldbRelativePath(storage.currentOs())).toString()

    /**
     * Says which LLDB Wasm debugging uses after the install, or that the installed one at [lldbPath] does not start.
     * Shows nothing if the check was cancelled. Can search PATH; not for the EDT.
     */
    internal fun showInstallNotification(project: Project?, result: WasiSdkInstallResult, lldbPath: String) {
        val problem = result.lldbProblem
        if (!result.activated && problem == null) return
        val version = "${result.version}.0"
        val settingsPath = WasmRuntimeSettings.getInstance().resolveLldb().takeIf { it.source == LldbSource.SETTINGS }?.path
        val isSettingsPath = settingsPath != null && isSameLldb(settingsPath, lldbPath)
        val group = NotificationGroupManager.getInstance().getNotificationGroup("hexana")

        if (problem != null) {
            val lines = listOfNotNull(
                lldbPath,
                problem.describeEnd(),
                HexanaBundle.message("hexana.notification.wasisdk.broken.unchanged"),
                if (isSettingsPath) HexanaBundle.message("hexana.notification.wasisdk.broken.same") else null,
            )
            val title = HexanaBundle.message("hexana.notification.wasisdk.broken.title", version)
            val warning = group.createNotification(title, toNotificationContent(lines), NotificationType.WARNING)
            WasiSdkOffer.addDownloadAction(warning, project)
            WasiSdkOffer.addSettingsAction(warning, project)
            warning.notify(project)
            return
        }

        val content = when {
            settingsPath == null -> HexanaBundle.message("hexana.notification.wasisdk.installed.content")
            isSettingsPath -> HexanaBundle.message("hexana.notification.wasisdk.installed.content.same")
            else -> HexanaBundle.message("hexana.notification.wasisdk.installed.content.path", escapeMarkup(settingsPath))
        }
        val title = HexanaBundle.message("hexana.notification.wasisdk.installed.title", version)
        val notification = group.createNotification(title, content, NotificationType.INFORMATION)
        if (settingsPath != null && !isSettingsPath) WasiSdkOffer.addSettingsAction(notification, project)
        notification.notify(project)
    }

    private fun sha256Hex(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).buffered(8192).use { stream ->
            val buf = ByteArray(8192)
            var read: Int
            while (stream.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
