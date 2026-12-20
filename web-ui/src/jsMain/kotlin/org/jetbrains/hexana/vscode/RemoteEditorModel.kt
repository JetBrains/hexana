package org.jetbrains.hexana.vscode

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.ParseCoverage
import org.jetbrains.hexana.providers.StructureRange
import kotlin.js.Promise

/** The id and title of the fixed first tab of a remote core Wasm or component document, filled by `hexana/structure`. */
const val REMOTE_SECTIONS_TAB: String = "Sections"

/**
 * What the live editor of a remote document is built from. `RemoteEditorContent` passes these to
 * `BinaryEditorContent` and draws [tabs]; nothing here holds the file.
 *
 * - The hex view reads through [hexBytes], which fetches 64 KiB pages with [RemoteClient.readRange], so it
 *   works before any `hexana/...` request is answered.
 * - There are no tabs from the local registry ([includeProviderTabs] is `false`) and no editing.
 * - [start] sends `hexana/structure` and `hexana/tabs` independently; each fills its own state.
 * - The fixed `Sections` tab exists only when [RemoteScreen.Live.structureTab] is set (core Wasm and component, as in
 *   the built-in viewer); a native file shows only its provider's `Sections` table.
 * - A structure failure is shown once: in the fixed Sections body, else in the panel body while no tab is selected.
 *   Otherwise it is only passed to [log].
 *
 * @param log writes a line to the host's log (a structure failure, for example)
 */
class RemoteEditorModel(
    private val client: RemoteClient,
    private val scope: CoroutineScope,
    private val live: RemoteScreen.Live,
    private val log: (String) -> Unit = {},
) {
    /**
     * The whole file's bytes, [RemoteScreen.Live.fileSize] long, none of them loaded up front (an empty head,
     * 64 KiB pages fetched with [RemoteClient.readRange]). The same instance on every read.
     */
    val hexBytes: PagedHexBytes = PagedHexBytes(ByteArray(0).toCommonByteBuffer(), live.fileSize, client::readRange)

    /** The toolbar's format label, from `hexana/open`. */
    val fileTypeLabelOverride: String
        get() = live.formatLabel

    /** `false`: the tabs come from the server, not from the local registry. */
    val includeProviderTabs: Boolean
        get() = false

    /** The file size, which makes the view read-only. */
    val partialFileSize: Long
        get() = live.fileSize

    /** `true`: a remote document cannot be edited. */
    val isReadOnly: Boolean
        get() = true

    /** The hex view's first offset: [RemoteScreen.Live.hexTopOffset]. */
    val initialHexTop: Long
        get() = live.hexTopOffset

    /** Whether the fixed `Sections` tab exists ([RemoteScreen.Live.structureTab]). */
    val structureTab: Boolean
        get() = live.structureTab

    /** The strip, with the fixed `Sections` tab first when [structureTab]; selects the restored tab when it exists. */
    val tabs: RemoteTabsModel = RemoteTabsModel(
        client,
        scope,
        if (live.structureTab) listOf(REMOTE_SECTIONS_TAB) else emptyList(),
        live.restoreTabId,
    )

    /**
     * `Could not read the structure of this file: <message>.` after `hexana/structure` failed, else `null`
     * (also while it is in flight).
     */
    var structureMessage: String? by mutableStateOf(null)
        private set

    private var structureAnswered by mutableStateOf(false)

    /**
     * The fixed Sections tab's body: `Preparing Sections…` until `hexana/structure` answers, then `null`, or
     * [structureMessage] when it failed. Always `null` without the fixed tab.
     */
    val sectionsBody: String?
        get() = when {
            !structureTab -> null
            structureMessage != null -> structureMessage
            structureAnswered -> null
            else -> "Preparing $REMOTE_SECTIONS_TAB…"
        }

    /** The structure ranges of the answer (offsets may pass 2 GiB), empty before it and after a failure. */
    var structureRanges: List<StructureRange> by mutableStateOf(emptyList())
        private set

    /**
     * `Prefix(_, "structures")` until `hexana/structure` answers, then what the answer says
     * (`whole` is [ParseCoverage.WholeFile], `prefix` is [ParseCoverage.Prefix]).
     */
    var coverageOverride: ParseCoverage by mutableStateOf(ParseCoverage.Prefix(0, "structures"))
        private set

    /** The structure overlay is drawn only once `hexana/structure` answered. */
    val overlayEnabled: Boolean
        get() = structureAnswered

    /** The partial-load note shows only for an answer whose coverage is a prefix, never while waiting or after a failure. */
    val showPartialLoadNote: Boolean
        get() = structureAnswered && coverageOverride is ParseCoverage.Prefix

    /**
     * What the panel shows while no tab is selected: the structure failure when there is no fixed tab to carry it,
     * else the strip's own body ([RemoteTabsModel.panelBody]).
     */
    val panelBody: String?
        get() {
            if (tabs.selectedId != null) return null
            if (!structureTab && structureMessage != null) return structureMessage
            return tabs.panelBody
        }

    /** Whether [panelBody] is a failure with a Retry under it. */
    val panelBodyHasRetry: Boolean
        get() {
            val body = panelBody ?: return false
            return body == structureMessage || tabs.strip.any { it.isStatusItem && it.status == RemoteTabStatus.Failed }
        }

    /**
     * Whether the tab panel is shown: it hides for an empty strip, as `HexanaPanel` does for an empty tab list,
     * except while a structure failure has to be shown in it.
     */
    val panelVisible: Boolean
        get() = tabs.strip.isNotEmpty() || (!structureTab && structureMessage != null)

    private val loaders = mutableMapOf<String, RemoteTableLoader>()

    /** Sends `hexana/structure` and starts [tabs]. Returns at once. */
    fun start() {
        requestStructure()
        tabs.start()
    }

    /**
     * After a structure failure: sends `hexana/structure` again, and once it answers, asks again for the tab list
     * and the placeholders that failed with the parse error.
     */
    fun retryStructure() {
        if (structureMessage == null) return
        structureMessage = null
        requestStructure(thenRetryTabs = true)
    }

    private fun requestStructure(thenRetryTabs: Boolean = false) {
        scope.launch {
            try {
                val answer = client.request(RemoteMethods.STRUCTURE).jsonObject
                structureRanges = answer["structureRanges"]?.jsonArray.orEmpty().map { element ->
                    val range = element.jsonObject
                    StructureRange(
                        offset = range.number("offset"),
                        size = range.number("size"),
                        label = range.text("label") ?: "",
                        tabName = range.text("tabName"),
                    )
                }
                val coverage = answer.getValue("coverage").jsonObject
                coverageOverride = if (coverage.text("kind") == "prefix") {
                    ParseCoverage.Prefix(coverage.number("parsedBytes"), coverage.text("missing") ?: "structures")
                } else {
                    ParseCoverage.WholeFile
                }
                structureAnswered = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("hexana/structure failed: ${e.message}")
                structureMessage = "Could not read the structure of this file: ${e.message}."
                return@launch
            }
            if (thenRetryTabs) tabs.retryAfterParseFailure()
        }
    }

    /** Whole-file search through [RemoteClient.search]. */
    fun onSearchFile(pattern: ByteArray, from: Long, reverse: Boolean): Promise<Long> = client.search(pattern, from, reverse)

    /**
     * The row loader of the resolved tab [info] (an ordinary tab or one inner tab of a group), one per tab id for
     * the life of this model, so a tab shown again keeps its rows. Not started; [RemoteTableLoader.start] does that.
     */
    fun tableLoader(info: JsonObject): RemoteTableLoader {
        val id = info.text("id") ?: ""
        return loaders.getOrPut(id) { RemoteTableLoader(client, scope, id, info.number("rowCount").toInt()) }
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A JSON number, which a JavaScript relay may have printed as `16.0`. */
    private fun JsonObject.number(name: String): Long {
        val content = (get(name) as? JsonPrimitive)?.content ?: return 0L
        return content.toLongOrNull() ?: content.toDouble().toLong()
    }
}
