package org.jetbrains.hexana.vscode

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * What the server answered to opening the file: the size (a `Long`, possibly past 2 GiB), the format label, and
 * [structureTab] (`format.structureTab`), which says whether the fixed Sections tab exists (core Wasm and component).
 */
data class RemoteOpenResult(val fileSize: Long, val formatLabel: String, val structureTab: Boolean = false)

/** An error object of a relayed request, as the host sends it. */
data class RemoteError(val kind: String, val message: String)

/** A message from the extension host about a document served by the language server. */
sealed interface RemoteHostEvent {
    /** `remote-status`: [phase] is `starting` (the server is not running yet) or `opening` (`hexana/open` in flight). */
    data class Status(val phase: String, val fileName: String) : RemoteHostEvent

    /** `load-remote`: `hexana/open` answered, the hex view can render. */
    data class Loaded(val fileName: String, val filePath: String, val open: RemoteOpenResult) : RemoteHostEvent

    /** `remote-response`: the one reply to a `remote-request`, either [result] or [error]. */
    data class Response(val requestId: String, val result: JsonElement?, val error: RemoteError?) : RemoteHostEvent

    /** `remote-document-changed`: [reason] is `modified`, `truncated` or `deleted`. */
    data class DocumentChanged(val reason: String) : RemoteHostEvent

    /** `remote-server-stopped`: the server died. [final] is `true` after a crash loop (no automatic reopening). */
    data class ServerStopped(val final: Boolean) : RemoteHostEvent

    /** `remote-open-failed`: `hexana/open` failed with the server's error [kind] and [message]. */
    data class OpenFailed(val kind: String, val message: String) : RemoteHostEvent
}

/** A button of an in-editor status message; [message] is the type of the message it posts to the host. */
enum class RemoteAction(val label: String, val message: String) {
    Retry("Retry", "remote-retry-open"),
    OpenInBuiltInViewer("Open in Built-in Viewer", "remote-open-builtin"),
    Restart("Restart", "remote-restart-server"),
    ShowLog("Show Log", "remote-show-log"),
}

/** What the editor area shows for a remote document. */
sealed interface RemoteScreen {
    /** Nothing has been announced yet. */
    data object Idle : RemoteScreen

    /**
     * Centered loading indicator with [text]. [slowText] is the muted second line, set once the wait passed
     * the slow threshold.
     */
    data class Loading(val text: String, val slowText: String? = null) : RemoteScreen

    /**
     * The editor layout: the hex view is live from here on.
     *
     * @param infoBar the thin bar above the content (`The file changed on disk. Reopening…`), or `null`
     * @param restoreTabId the tab to select again after a reopen, or `null` on a first open
     * @param hexTopOffset the offset the hex view starts at: 0 on a first open, the previous top after a reopen
     * @param structureTab whether the fixed Sections tab exists ([RemoteOpenResult.structureTab])
     */
    data class Live(
        val fileName: String,
        val filePath: String,
        val fileSize: Long,
        val formatLabel: String,
        val infoBar: String? = null,
        val restoreTabId: String? = null,
        val hexTopOffset: Long = 0,
        val structureTab: Boolean = false,
    ) : RemoteScreen

    /** A message in the editor area with the [actions] under it, in this order. */
    data class Status(val text: String, val actions: List<RemoteAction> = emptyList()) : RemoteScreen

    /** The editor now shows the built-in viewer (a `load-wasm` arrived after remote mode). */
    data object BuiltIn : RemoteScreen
}

/**
 * The reducer behind the editor area of a remote document: host messages in, [screen] out. It also remembers the
 * selected tab id and the hex top offset across reopenings (file changed, server restart), so
 * [RemoteScreen.Live] after a reopen carries them.
 *
 * Snapshot state, so a composition reading [screen] follows it. [scope] runs the slow-open timer.
 */
class RemoteEditorState(
    private val scope: CoroutineScope,
    private val post: (type: String) -> Unit,
    private val slowAfterMs: Long = SLOW_OPEN_AFTER_MS,
) {
    /** The state to draw. */
    var screen: RemoteScreen by mutableStateOf(RemoteScreen.Idle)
        private set

    /** The file named by the last `Status` or `Loaded`, for the open-failed message. */
    private var lastFileName = ""
    private var rememberedTabId: String? = null
    private var rememberedHexTop = 0L
    private var slowTimer: Job? = null

    private fun show(next: RemoteScreen) {
        slowTimer?.cancel()
        slowTimer = null
        screen = next
    }

    /**
     * Applies [event].
     * - `Status(starting, _)`: `Loading("Starting the Hexana language server…")`.
     * - `Status(opening, name)`: `Loading("Opening <name>…")`; after [slowAfterMs] still waiting, `slowText` is
     *   `This is taking longer than usual. Close the editor to cancel.`. The timer ends when the state changes.
     * - `Loaded`: `Live`, with the remembered tab id and the remembered hex top offset when it is smaller than
     *   the new file size, else 0.
     * - `DocumentChanged(modified | truncated)` while live: the same `Live` with `infoBar`
     *   `The file changed on disk. Reopening…`. `deleted`: `Status("The file was deleted.")`, no actions.
     * - `ServerStopped(false)`: `Loading("The Hexana language server stopped. Reopening…")`.
     *   `ServerStopped(true)`: `Status("The Hexana language server stopped after repeated crashes.",
     *   [OpenInBuiltInViewer, Restart, ShowLog])`.
     * - `OpenFailed`: `Status("Could not open <name> on the Hexana language server: <message>.",
     *   [Retry, OpenInBuiltInViewer, ShowLog])`, where `<name>` is the file of the last `Status` or `Loaded`
     *   and `<message>` depends on the kind: `ioError` and `tooLarge` use the server's message, `fileGone` is
     *   `the file no longer exists`, anything else is `internal error, see the log`.
     * - `Response` is not a screen change and is ignored here.
     */
    fun onEvent(event: RemoteHostEvent) {
        when (event) {
            is RemoteHostEvent.Status -> {
                lastFileName = event.fileName
                if (event.phase == "opening") {
                    val loading = RemoteScreen.Loading("Opening ${event.fileName}…")
                    show(loading)
                    slowTimer = scope.launch {
                        delay(slowAfterMs)
                        if (screen == loading) screen = loading.copy(slowText = SLOW_OPEN_TEXT)
                    }
                } else {
                    show(RemoteScreen.Loading("Starting the Hexana language server…"))
                }
            }
            is RemoteHostEvent.Loaded -> {
                lastFileName = event.fileName
                val size = event.open.fileSize
                show(
                    RemoteScreen.Live(
                        fileName = event.fileName,
                        filePath = event.filePath,
                        fileSize = size,
                        formatLabel = event.open.formatLabel,
                        restoreTabId = rememberedTabId,
                        hexTopOffset = rememberedHexTop.takeIf { it < size } ?: 0L,
                        structureTab = event.open.structureTab,
                    ),
                )
            }
            is RemoteHostEvent.DocumentChanged -> {
                if (event.reason == "deleted") {
                    show(RemoteScreen.Status("The file was deleted."))
                } else {
                    (screen as? RemoteScreen.Live)?.let { show(it.copy(infoBar = "The file changed on disk. Reopening…")) }
                }
            }
            is RemoteHostEvent.ServerStopped -> show(
                if (event.final) {
                    RemoteScreen.Status(
                        "The Hexana language server stopped after repeated crashes.",
                        listOf(RemoteAction.OpenInBuiltInViewer, RemoteAction.Restart, RemoteAction.ShowLog),
                    )
                } else {
                    RemoteScreen.Loading("The Hexana language server stopped. Reopening…")
                },
            )
            is RemoteHostEvent.OpenFailed -> {
                val message = when (event.kind) {
                    "ioError", "tooLarge" -> event.message
                    "fileGone" -> "the file no longer exists"
                    else -> "internal error, see the log"
                }
                show(
                    RemoteScreen.Status(
                        "Could not open $lastFileName on the Hexana language server: $message.",
                        listOf(RemoteAction.Retry, RemoteAction.OpenInBuiltInViewer, RemoteAction.ShowLog),
                    ),
                )
            }
            is RemoteHostEvent.Response -> Unit
        }
    }

    /** A `load-wasm` arrived: the host switched this editor to the built-in viewer. */
    fun onBuiltInLoaded() {
        show(RemoteScreen.BuiltIn)
    }

    /** The user selected tab [id]; kept for the next reopening. */
    fun onTabSelected(id: String) {
        rememberedTabId = id
    }

    /** The hex view's top offset changed to [offset]; kept for the next reopening. */
    fun onHexTopOffset(offset: Long) {
        rememberedHexTop = offset
    }

    /** The user pressed [action]: posts `action.message` to the host, once. */
    fun perform(action: RemoteAction) {
        post(action.message)
    }

    companion object {
        /** How long `Opening <name>…` waits before it adds the slow line. */
        const val SLOW_OPEN_AFTER_MS: Long = 10_000

        private const val SLOW_OPEN_TEXT = "This is taking longer than usual. Close the editor to cancel."
    }
}
