package org.jetbrains.hexana.vscode

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Rows asked for with one `hexana/tableRows`. */
const val REMOTE_TABLE_PAGE_SIZE: Int = 5_000

/** The most rows of one table a remote webview loads. */
const val REMOTE_TABLE_ROW_CAP: Int = 50_000

/** Where the rows of a remote table are in loading. */
enum class RemoteTableStatus {
    /** The first page is in flight; nothing to show. */
    LoadingFirstPage,

    /** Some rows are shown and more are coming. */
    LoadingMore,

    /** Every row up to the cap is loaded. */
    Complete,

    /** A page failed; no table is shown. */
    Failed,
}

/**
 * Loads the rows of one resolved tab, [REMOTE_TABLE_PAGE_SIZE] at a time up to [REMOTE_TABLE_ROW_CAP].
 *
 * [rows] only grows: row `i` keeps its index while later pages append, so the view's sort ([sortColumn],
 * [sortAscending]) and selected row ([selectedRow]), which are kept here as indices, stay valid. Numbers in the
 * texts use `,` as the thousands separator.
 *
 * Snapshot state, so a composition reading it follows it.
 *
 * @param rowCount the `rowCount` of the tab's `TabInfo`
 */
class RemoteTableLoader(
    private val client: RemoteClient,
    private val scope: CoroutineScope,
    private val tabId: String,
    private val rowCount: Int,
) {
    var status: RemoteTableStatus by mutableStateOf(RemoteTableStatus.LoadingFirstPage)
        private set

    /** The `RowWire`s loaded so far, empty after a failure (there is no partial table). */
    var rows: List<JsonObject> by mutableStateOf(emptyList())
        private set

    private var failure: String? by mutableStateOf(null)
    private var job: Job? = null
    private var started = false

    /** The rows this loader fetches: all of them, at most [REMOTE_TABLE_ROW_CAP]. */
    private val target: Int get() = minOf(rowCount, REMOTE_TABLE_ROW_CAP)

    /**
     * The line above the table. While more rows come: `Loading rows: <loaded> of <target>…`, where target is
     * the rows that will be loaded, at most the cap. Once complete, for a table over the cap:
     * `Showing the first 50,000 of <rowCount> rows. Sorting and search apply to these rows only.`. Otherwise `null`.
     */
    val prologue: String?
        get() = when {
            status == RemoteTableStatus.LoadingMore ->
                "Loading rows: ${formatCount(rows.size.toLong())} of ${formatCount(target.toLong())}…"
            status == RemoteTableStatus.Complete && rowCount > REMOTE_TABLE_ROW_CAP ->
                "Showing the first ${formatCount(REMOTE_TABLE_ROW_CAP.toLong())} of ${formatCount(rowCount.toLong())} rows. " +
                    "Sorting and search apply to these rows only."
            else -> null
        }

    /** `Loading rows…` before the first page, `Could not load rows: <message>.` after a failure, else `null`. */
    val bodyText: String?
        get() = when (status) {
            RemoteTableStatus.LoadingFirstPage -> "Loading rows…"
            RemoteTableStatus.Failed -> "Could not load rows: $failure."
            else -> null
        }

    /** The sort the view applies, as a column index, or `null` for the descriptor's default. Survives appended pages. */
    var sortColumn: Int? = null

    var sortAscending: Boolean = true

    /** The selected row's index, or `null`. Survives appended pages. */
    var selectedRow: Int? = null

    /**
     * Requests `hexana/tableRows` `{tabId, from, count}` for `from` = 0, 5,000, ... one page after the other
     * (`count` at most 5,000, never past the cap). Returns at once; a table with no rows sends nothing.
     */
    fun start() {
        // Idempotent: a tab shown again keeps the rows it has.
        if (started) return
        started = true
        load()
    }

    /** After a failure: forgets the rows and loads again from row 0. */
    fun retry() {
        job?.cancel()
        started = true
        load()
    }

    private fun load() {
        rows = emptyList()
        failure = null
        if (target == 0) {
            status = RemoteTableStatus.Complete
            return
        }
        status = RemoteTableStatus.LoadingFirstPage
        job = scope.launch {
            var from = 0
            while (from < target) {
                val count = minOf(REMOTE_TABLE_PAGE_SIZE, target - from)
                val params = buildJsonObject {
                    put("tabId", tabId)
                    put("from", from)
                    put("count", count)
                }
                val page = try {
                    client.request(RemoteMethods.TABLE_ROWS, params).jsonObject.getValue("rows").jsonArray.map { it.jsonObject }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    rows = emptyList()
                    failure = e.message ?: "unknown error"
                    status = RemoteTableStatus.Failed
                    return@launch
                }
                // A short page (the table shrank) ends the loading instead of asking for the same rows again.
                if (page.isEmpty()) break
                rows = rows + page
                from += page.size
                status = if (from < target) RemoteTableStatus.LoadingMore else RemoteTableStatus.Complete
            }
            status = RemoteTableStatus.Complete
        }
    }
}
