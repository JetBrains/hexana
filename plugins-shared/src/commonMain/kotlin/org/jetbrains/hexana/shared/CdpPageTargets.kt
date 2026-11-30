package org.jetbrains.hexana.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A page (tab) a browser's DevTools endpoint lists in `/json`. */
data class CdpPageTarget(
    val id: String,
    val title: String,
    val url: String,
    val webSocketDebuggerUrl: String,
) {
    /** What a chooser shows: the title, or the URL for an untitled page. */
    val label: String get() = title.ifBlank { url }
}

/**
 * Picks the tab a browser attach connects to. The browser lists its targets
 * at `http://127.0.0.1:<port>/json`; [debuggablePages] keeps the pages a
 * Wasm debugger can use, and hosts let the user choose when more than one
 * is left (IntelliJ: a popup, VS Code: a QuickPick or the `pageUrl`
 * configuration attribute, see [matchingPages]).
 */
object CdpPageTargets {

    /**
     * Pages from a `/json` response body, in the browser's order (most
     * recently active first). Service workers, iframes, extensions and other
     * non-page targets are dropped, as are targets another client already
     * holds (no `webSocketDebuggerUrl`). Browser-internal pages
     * (`chrome://`, `devtools://`, ...) are dropped too, unless nothing else
     * is open. A body that is not a target list yields no pages.
     */
    fun debuggablePages(targetsJson: String): List<CdpPageTarget> {
        val targets = try {
            Json.parseToJsonElement(targetsJson) as? JsonArray
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val pages = targets.mapNotNull { element ->
            val target = element as? JsonObject ?: return@mapNotNull null
            if (target.string("type") != "page") return@mapNotNull null
            val ws = target.string("webSocketDebuggerUrl")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CdpPageTarget(
                id = target.string("id").orEmpty(),
                title = target.string("title").orEmpty(),
                url = target.string("url").orEmpty(),
                webSocketDebuggerUrl = ws,
            )
        }
        return pages.filterNot { isBrowserInternal(it.url) }.ifEmpty { pages }
    }

    /**
     * Pages whose URL or title contains [filter] (case-insensitive). A blank
     * filter matches every page.
     */
    fun matchingPages(pages: List<CdpPageTarget>, filter: String?): List<CdpPageTarget> {
        val needle = filter?.trim().orEmpty()
        if (needle.isEmpty()) return pages
        return pages.filter { it.url.contains(needle, ignoreCase = true) || it.title.contains(needle, ignoreCase = true) }
    }

    private fun isBrowserInternal(url: String): Boolean = INTERNAL_SCHEMES.any { url.startsWith(it) }

    private val INTERNAL_SCHEMES = listOf(
        "devtools://", "chrome://", "chrome-untrusted://", "chrome-extension://", "chrome-search://",
        "edge://", "brave://", "about:blank",
    )

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
