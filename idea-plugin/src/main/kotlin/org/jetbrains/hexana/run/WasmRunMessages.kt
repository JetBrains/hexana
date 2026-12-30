package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.shared.WasmDebugInfoPart
import java.io.File
import java.nio.file.FileSystemException

/** The reason of a failed start for the user: the message of [e], or its class when it has none. */
internal fun failureReason(e: Throwable): String =
    e.message?.takeIf { it.isNotBlank() } ?: HexanaBundle.message("hexana.notification.run.reason.unexpected", e.javaClass.name)

/** The started file could not be opened. */
internal fun unreadableFile(cause: Throwable? = null): ExecutionException =
    ExecutionException(HexanaBundle.message("hexana.notification.run.reason.file"), cause)

/**
 * Runs [block] and turns every failure into an [ExecutionException], which the platform shows to the user. A
 * cancellation passes unchanged. [startedFile] is the path of the started file: when that file cannot be opened, the
 * reason says so.
 */
internal inline fun <T> reportingFailures(startedFile: String? = null, block: () -> T): T =
    try {
        block()
    } catch (e: Exception) {
        throw reportedFailure(e, startedFile)
    }

internal fun reportedFailure(e: Exception, startedFile: String?): Exception {
    if (e is ProcessCanceledException) return e
    // The user sees only the reason, and it can point to the log.
    if (e !is ExecutionException || e.cause != null) LOG.warn("Cannot run ${startedFile.orEmpty()}", e)
    return when {
        e is ExecutionException -> e
        // The message of such an exception is only a path.
        e is FileSystemException && startedFile != null && e.file != null && File(e.file) == File(startedFile) -> unreadableFile(e)
        else -> ExecutionException(failureReason(e), e)
    }
}

private val LOG = Logger.getInstance("org.jetbrains.hexana.run.WasmRunMessages")

/** Says that an import has no provider and which files were skipped; [message] is plain text. */
internal fun notifySkippedFiles(project: Project, fileName: String, message: String) =
    notifyRun(project, NotificationType.WARNING, HexanaBundle.message("hexana.notification.run.unresolved.title", fileName), message)

/** Says that the start goes on with the original file; [error] is a complete sentence in plain text. */
internal fun notifyCompositionFailed(project: Project, error: String) = notifyRun(
    project,
    NotificationType.WARNING,
    HexanaBundle.message("hexana.notification.run.composition.title"),
    HexanaBundle.message("hexana.notification.run.composition.content", error),
)

/** Says that nothing was started, with the reason of [failure]. */
internal fun notifyStartFailed(project: Project, fileName: String, failure: Throwable) = notifyRun(
    project,
    NotificationType.ERROR,
    HexanaBundle.message("hexana.notification.run.failed.title", fileName),
    failureReason(failure),
)

/** Says which parts of the debug info Hexana could not read; [fileName] is null for an attached module without a file. */
internal fun notifyIncompleteDebugInfo(
    project: Project,
    fileName: String?,
    kind: DebugInfoNotice.Kind,
    missing: Set<WasmDebugInfoPart>,
) = notifyRun(
    project,
    NotificationType.WARNING,
    if (fileName == null) HexanaBundle.message("hexana.notification.debugInfo.incomplete.attached.title")
    else HexanaBundle.message("hexana.notification.debugInfo.incomplete.title", fileName),
    when (kind) {
        DebugInfoNotice.Kind.LLDB -> HexanaBundle.message("hexana.notification.debugInfo.incomplete.lldb.content")
        DebugInfoNotice.Kind.CDP -> HexanaBundle.message(
            "hexana.notification.debugInfo.incomplete.content",
            missing.sorted().joinToString(transform = ::partName),
            missing.sorted().mapNotNull(::partEffect).joinToString(" "),
        )
    },
)

private fun partName(part: WasmDebugInfoPart): String = when (part) {
    WasmDebugInfoPart.SOURCE_POSITIONS -> HexanaBundle.message("hexana.notification.debugInfo.part.sourcePositions")
    WasmDebugInfoPart.VARIABLES -> HexanaBundle.message("hexana.notification.debugInfo.part.variables")
    WasmDebugInfoPart.INLINED_CALLS -> HexanaBundle.message("hexana.notification.debugInfo.part.inlinedCalls")
}

private fun partEffect(part: WasmDebugInfoPart): String? = when (part) {
    WasmDebugInfoPart.SOURCE_POSITIONS -> HexanaBundle.message("hexana.notification.debugInfo.effect.sourcePositions")
    WasmDebugInfoPart.VARIABLES -> HexanaBundle.message("hexana.notification.debugInfo.effect.variables")
    // Never missing without the variables.
    WasmDebugInfoPart.INLINED_CALLS -> null
}

private fun notifyRun(project: Project, type: NotificationType, title: String, content: String) {
    NotificationGroupManager.getInstance().getNotificationGroup("hexana")
        .createNotification(escapeMarkup(title), escapeMarkup(content), type)
        .notify(project)
}

/**
 * Balloons show HTML, while file names, import names and the output of tools are plain text. Quotes stay as they are:
 * the text never stands in an attribute, and the notification log would show the entities.
 */
internal fun escapeMarkup(text: String): String =
    StringUtil.replace(text, listOf("&", "<", ">"), listOf("&amp;", "&lt;", "&gt;"))
