package org.jetbrains.hexana.vscode

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.remote.TabOrderKey
import org.jetbrains.hexana.shared.remote.orderTableTabs

/** Where a remote tab is on its way from placeholder to table. */
enum class RemoteTabStatus { Resolving, Resolved, Failed }

/**
 * One entry of the strip: a tab, or a status item that stands for tabs not known yet.
 *
 * @param bodyText what the body shows instead of a table: `Preparing <title>…` while [RemoteTabStatus.Resolving],
 *   `Could not prepare this tab: <message>.` (with a Retry) when [RemoteTabStatus.Failed], else `null`. A status item
 *   carries the panel body text (`Preparing tabs…` or `Could not prepare the tabs for this file: <message>.`).
 * @param info the server's `TabInfo` once [RemoteTabStatus.Resolved]; `null` for a fixed tab and before that
 * @param isStatusItem `true` for the item of a `provider` placeholder or of a failed tab list: it is drawn
 *   muted in the strip, never selected, and is a focusable Retry link only once it failed
 */
class RemoteTabEntry(
    val id: String,
    val title: String,
    val status: RemoteTabStatus,
    val bodyText: String?,
    val info: JsonObject?,
    val isStatusItem: Boolean = false,
) {
    /** Whether keyboard focus stops here: every tab, and a status item only as a Retry link. */
    val focusable: Boolean
        get() = !isStatusItem || status == RemoteTabStatus.Failed

    /** Whether this entry can be the selected tab; a status item never is. */
    val selectable: Boolean
        get() = !isStatusItem

    /** The ARIA role of the strip entry. */
    val role: String
        get() = if (isStatusItem) "status" else "tab"
}

/**
 * The tab strip of a remote document. `hexana/tabs` gives placeholders at once; each one is then resolved by its own
 * `hexana/tab`, so a slow tab delays only itself.
 *
 * - Placeholders appear in the shared strip order ([org.jetbrains.hexana.shared.remote.orderTableTabs]), after the
 *   [leadingTabs]. A named placeholder is a tab from the start; a `provider` placeholder is a status item
 *   (`Preparing tabs…`, then `⚠ Tabs unavailable · Retry` on failure) that its tabs replace; however many there are,
 *   the strip shows at most one preparing item and one failed item. A `remainder`
 *   placeholder has no strip item: it is requested once every named placeholder of its provider resolved or failed,
 *   and its tabs are inserted at their own order keys; an empty answer or a failure shows nothing.
 * - A resolved tab takes its placeholder's place. `{tabs: []}` removes the placeholder. A placeholder that fails
 *   with `parseFailed` is removed too, without an error: the parse failure is shown once, by the editor
 *   ([retryAfterParseFailure] asks for it again).
 * - Selection: the first tab in strip order, once it exists (a status item still preparing before it holds the
 *   choice back; a failed one does not). When the selected tab is removed, the selectable tab before it is selected,
 *   or the first one. An insertion never moves the selection.
 * - [restoreTabId] is selected as soon as a tab with that id exists, unless [select] was called before.
 *
 * Snapshot state, so a composition reading [strip] or [selectedId] follows it.
 */
class RemoteTabsModel(
    private val client: RemoteClient,
    private val scope: CoroutineScope,
    private val leadingTabs: List<String> = emptyList(),
    private val restoreTabId: String? = null,
) {
    /**
     * One server tab, placeholder or status item with its place in the strip. [placeholder] is what `hexana/tab`
     * resolves, for an entry that is still a placeholder.
     */
    private class Slot(val entry: RemoteTabEntry, val key: TabOrderKey, val placeholder: JsonObject?)

    private var slots: List<Slot> = emptyList()
    private val leading = leadingTabs.map { RemoteTabEntry(it, it, RemoteTabStatus.Resolved, null, null) }

    /** The entries to draw: [leadingTabs] (status [RemoteTabStatus.Resolved], no info), then the server's. */
    var strip: List<RemoteTabEntry> by mutableStateOf(leading)
        private set

    /** The id of the selected tab, or `null` while no tab can be selected yet. */
    var selectedId: String? by mutableStateOf(null)
        private set

    /** The muted second line under `Preparing tabs…`, once that has shown for [SLOW_AFTER_MS]; else `null`. */
    var panelBodySlowText: String? by mutableStateOf(null)
        private set

    private var userSelected = false
    private var restorePending = restoreTabId != null
    private var slowTimer: Job? = null

    /** Placeholders removed because they failed with `parseFailed`. */
    private val removedForParse = mutableListOf<JsonObject>()
    private var listFailedForParse = false

    /** Remainder placeholders not requested yet: they wait for the named placeholders of their provider. */
    private val pendingRemainders = mutableListOf<JsonObject>()

    init {
        reconcile(emptyList())
    }

    /**
     * What the panel shows when no tab is selected: the failed status item's message, else `Preparing tabs…` while
     * a status item is preparing; `null` while a tab is selected or there is nothing to say.
     */
    val panelBody: String?
        get() {
            if (selectedId != null) return null
            val items = strip.filter { it.isStatusItem }
            return items.firstOrNull { it.status == RemoteTabStatus.Failed }?.bodyText
                ?: items.firstOrNull { it.status == RemoteTabStatus.Resolving }?.bodyText
        }

    /**
     * Sends `hexana/tabs` (no parameters), then `hexana/tab` with `{placeholderId}` for every placeholder without
     * waiting for any answer. Returns at once.
     */
    fun start() {
        requestList()
    }

    /** The user selects tab [id]. A status item or an id that is not in the strip is ignored. */
    fun select(id: String) {
        val entry = strip.firstOrNull { it.id == id } ?: return
        if (!entry.selectable) return
        userSelected = true
        selectedId = id
        syncSlowTimer()
    }

    /**
     * Re-sends what failed for entry [id]: `hexana/tab` for a [RemoteTabStatus.Failed] tab, which goes back to
     * preparing. The failed status item stands for every failed provider placeholder and for a failed tab list, so
     * retrying it re-sends all of them: `hexana/tab` for each placeholder, `hexana/tabs` for the list.
     */
    fun retry(id: String) {
        val slot = slots.firstOrNull { it.entry.id == id && it.entry.status == RemoteTabStatus.Failed } ?: return
        val failed = if (slot.entry.isStatusItem) {
            slots.filter { it.entry.isStatusItem && it.entry.status == RemoteTabStatus.Failed }
        } else {
            listOf(slot)
        }
        update(
            slots.mapNotNull { s ->
                val placeholder = s.placeholder
                when {
                    failed.none { it === s } -> s
                    placeholder == null -> null
                    else -> Slot(preparingEntry(placeholder), s.key, placeholder)
                }
            },
        )
        if (failed.any { it.placeholder == null }) requestList()
        failed.mapNotNull { it.placeholder }.forEach { resolve(it) }
    }

    /**
     * After the parse failure was cleared (a later `hexana/structure` answered): asks again for the tab list when it
     * failed with `parseFailed`, and for every placeholder removed for that reason.
     */
    fun retryAfterParseFailure() {
        if (listFailedForParse) {
            listFailedForParse = false
            requestList()
        }
        val again = removedForParse.toList()
        removedForParse.clear()
        if (again.isEmpty()) return
        update(slots + again.map { Slot(preparingEntry(it), it.orderKey(), it) })
        again.forEach { resolve(it) }
    }

    private fun requestList() {
        scope.launch {
            val placeholders = try {
                client.request(RemoteMethods.TABS).jsonObject.getValue("placeholders").jsonArray.map { it.jsonObject }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e.isParseFailure()) {
                    listFailedForParse = true
                } else {
                    val item = failedItem(TAB_LIST_ITEM_ID, e.message)
                    update(slots + Slot(item, TabOrderKey(TabPriority.High, Int.MAX_VALUE, 0), null))
                }
                return@launch
            }
            val (remainders, named) = placeholders.partition { it.isRemainder() }
            pendingRemainders += remainders
            update(slots + named.map { Slot(preparingEntry(it), it.orderKey(), it) })
            named.forEach { resolve(it) }
        }
    }

    /**
     * Sends `hexana/tab` for every waiting remainder placeholder whose provider has no named placeholder left to
     * resolve. A failed named placeholder counts as settled.
     */
    private fun requestSettledRemainders() {
        val ready = pendingRemainders.filter { remainder ->
            val provider = remainder.orderKey().providerIndex
            slots.none { it.placeholder != null && it.entry.status == RemoteTabStatus.Resolving && it.key.providerIndex == provider }
        }
        if (ready.isEmpty()) return
        pendingRemainders -= ready.toSet()
        ready.forEach { resolveRemainder(it) }
    }

    /**
     * Resolves a remainder placeholder: its tabs are inserted at their own order keys. It has no strip item, so
     * an empty answer or a failure changes nothing on screen; a failure is only logged.
     */
    private fun resolveRemainder(placeholder: JsonObject) {
        val id = placeholder.text("id")
        scope.launch {
            val tabs = try {
                client.request(RemoteMethods.TAB, buildJsonObject { put("placeholderId", id) })
                    .jsonObject.getValue("tabs").jsonArray.map { it.jsonObject }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                console.warn("[Hexana] The remaining tabs of placeholder $id are unavailable:", e.message)
                return@launch
            }
            if (tabs.isEmpty()) return@launch
            update(slots + tabs.map { info -> Slot(resolvedEntry(info), info.orderKey(), null) })
        }
    }

    private fun resolve(placeholder: JsonObject) {
        val id = placeholder.text("id")
        val isProvider = placeholder.isProvider()
        scope.launch {
            val tabs = try {
                client.request(RemoteMethods.TAB, buildJsonObject { put("placeholderId", id) })
                    .jsonObject.getValue("tabs").jsonArray.map { it.jsonObject }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e.isParseFailure()) {
                    removedForParse += placeholder
                    replace(id, emptyList())
                    return@launch
                }
                val failed = if (isProvider) {
                    failedItem(id, e.message)
                } else {
                    RemoteTabEntry(id, placeholder.text("title"), RemoteTabStatus.Failed, "Could not prepare this tab: ${e.message}.", null)
                }
                replace(id, listOf(Slot(failed, placeholder.orderKey(), placeholder)))
                return@launch
            }
            replace(
                id,
                tabs.map { info ->
                    // A table or group keeps its placeholder's place; a provider's tabs take their own.
                    val key = if (isProvider) info.orderKey() else placeholder.orderKey()
                    Slot(resolvedEntry(info), key, null)
                },
            )
        }
    }

    private fun replace(id: String, with: List<Slot>) {
        val index = slots.indexOfFirst { it.entry.id == id }
        if (index < 0) return
        update(slots.subList(0, index) + with + slots.subList(index + 1, slots.size))
    }

    private fun update(next: List<Slot>) {
        val previous = strip
        slots = next
        val ordered = orderTableTabs(next) { it.key }
        strip = leading + oneItemPerStatus((ordered.normal + ordered.low).map { it.entry })
        reconcile(previous)
        syncSlowTimer()
        requestSettledRemainders()
    }

    /**
     * At most one `Preparing tabs…` item and one failed item. Every provider without a name probe has a placeholder,
     * also those that have no tabs for this file, so there can be many status items; the strip shows the first of
     * each kind and the others wait in [slots].
     */
    private fun oneItemPerStatus(entries: List<RemoteTabEntry>): List<RemoteTabEntry> {
        val shown = mutableSetOf<RemoteTabStatus>()
        return entries.filter { !it.isStatusItem || shown.add(it.status) }
    }

    /** Keeps the selection on a tab that exists, applying the default, the restored id and the removal rule. */
    private fun reconcile(previous: List<RemoteTabEntry>) {
        val selectable = strip.filter { it.selectable }.map { it.id }
        if (restorePending && !userSelected && restoreTabId in selectable) {
            restorePending = false
            selectedId = restoreTabId
            return
        }
        val current = selectedId
        if (current != null && current in selectable) return
        selectedId = if (current == null) {
            firstInOrder()
        } else {
            // The selected tab went away: the nearest earlier tab that is still there, else the first.
            previous.map { it.id }.takeWhile { it != current }.lastOrNull { it in selectable } ?: firstInOrder()
        }
    }

    /** The first tab in strip order, or `null` while a status item before it is still preparing. */
    private fun firstInOrder(): String? {
        for (entry in strip) {
            if (!entry.isStatusItem) return entry.id
            if (entry.status == RemoteTabStatus.Resolving) return null
        }
        return null
    }

    private fun syncSlowTimer() {
        if (panelBody == PREPARING_TABS) {
            if (slowTimer == null) {
                slowTimer = scope.launch {
                    delay(SLOW_AFTER_MS)
                    if (panelBody == PREPARING_TABS) panelBodySlowText = SLOW_TEXT
                }
            }
        } else {
            slowTimer?.cancel()
            slowTimer = null
            panelBodySlowText = null
        }
    }

    private fun preparingEntry(placeholder: JsonObject): RemoteTabEntry {
        val id = placeholder.text("id")
        if (placeholder.isProvider()) return RemoteTabEntry(id, PREPARING_TABS, RemoteTabStatus.Resolving, PREPARING_TABS, null, true)
        val title = placeholder.text("title")
        return RemoteTabEntry(id, title, RemoteTabStatus.Resolving, "Preparing $title…", null)
    }

    private fun resolvedEntry(info: JsonObject) =
        RemoteTabEntry(info.text("id"), info.text("title"), RemoteTabStatus.Resolved, null, info)

    private fun failedItem(id: String, message: String?) = RemoteTabEntry(
        id,
        "\u26A0 Tabs unavailable \u00B7 Retry",
        RemoteTabStatus.Failed,
        "Could not prepare the tabs for this file: $message.",
        null,
        isStatusItem = true,
    )

    private fun Throwable.isParseFailure() = this is RemoteRequestException && kind == PARSE_FAILED

    private fun JsonObject.isProvider() = text("kind") == "provider"

    private fun JsonObject.isRemainder() = text("kind") == "remainder"

    private fun JsonObject.text(name: String): String = (get(name) as? JsonPrimitive)?.content ?: ""

    private fun JsonObject.orderKey() = TabOrderKey(
        priority = TabPriority.entries.firstOrNull { it.name == text("priority") } ?: TabPriority.High,
        providerIndex = text("providerIndex").toDoubleOrNull()?.toInt() ?: 0,
        indexInProvider = text("indexInProvider").toDoubleOrNull()?.toInt() ?: 0,
        subIndex = text("subIndex").toDoubleOrNull()?.toInt() ?: 0,
    )

    companion object {
        /** The error kind of a request that failed because the file could not be parsed. */
        const val PARSE_FAILED: String = "parseFailed"

        /** How long `Preparing tabs…` shows before the slow line is added. */
        const val SLOW_AFTER_MS: Long = 10_000

        /** The id of the status item that stands for a failed `hexana/tabs`. */
        const val TAB_LIST_ITEM_ID: String = "*"

        private const val PREPARING_TABS = "Preparing tabs…"
        private const val SLOW_TEXT = "Large files can take a while. The hex view is ready to use."
    }
}
