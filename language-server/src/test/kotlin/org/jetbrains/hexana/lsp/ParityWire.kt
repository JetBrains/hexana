package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import org.jetbrains.hexana.shared.TableTabsProviderRegistry
import java.nio.file.Path
import java.util.Base64
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Small JSON accessors for the parity tests. The `wire` prefix keeps them apart from other test helpers.

internal fun JsonObject.wireStr(key: String): String = getValue(key).jsonPrimitive.content

internal fun JsonObject.wireInt(key: String): Int = getValue(key).jsonPrimitive.int

internal fun JsonObject.wireLong(key: String): Long = getValue(key).jsonPrimitive.long

/** The string at [key], or `null` when it is absent or JSON null. */
internal fun JsonObject.wireOptStr(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/** The objects of the array at [key]; empty when it is absent or JSON null. */
internal fun JsonObject.wireObjects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.map { it.jsonObject }.orEmpty()

internal fun JsonObject.wireObjectOrNull(key: String): JsonObject? =
    this[key]?.takeIf { it !is JsonNull }?.jsonObject

/**
 * What the in-process side expects a resolved tab to be: the entry `HexanaPanel` builds for a
 * table descriptor or a grouped descriptor.
 *
 * @param id `"<providerIndex>:<name>"`, the placeholder id the resolved tab keeps
 * @param title the tab title, `"<group>: <inner>"` for a group with one inner tab
 * @param descriptor the table of an ordinary tab or of a group with one inner tab
 * @param group the group, for a grouped tab
 */
internal class ExpectedTab(
    val id: String,
    val title: String,
    val priority: TabPriority,
    val providerIndex: Int,
    val indexInProvider: Int,
    val descriptor: TableTabDescriptor?,
    val group: GroupedTableTabDescriptor?,
)

/**
 * The tabs [providers] give [provider], in display order: per provider the ordinary tabs and then the
 * grouped ones, sorted by (priority, provider index, index in provider). A group with no inner tab and
 * no empty message is dropped. Low-priority entries land after the others, as `HexanaPanel` places them.
 * Written here on purpose, independent of the server's and the shared ordering code.
 */
internal fun expectedTabs(
    provider: BinaryProvider,
    fileName: String,
    providers: List<TableTabsProvider> = TableTabsProviderRegistry.providers,
): List<ExpectedTab> {
    val context = TableTabsContext(fileName = fileName)
    val entries = mutableListOf<ExpectedTab>()
    for ((providerIndex, tabsProvider) in providers.withIndex()) {
        var index = 0
        for (descriptor in tabsProvider.tableTabs(provider, context)) {
            entries += ExpectedTab(
                "$providerIndex:${descriptor.name}", descriptor.name, descriptor.priority, providerIndex, index++, descriptor, null,
            )
        }
        for (group in tabsProvider.groupedTabs(provider, context)) {
            val inner = group.innerTabs
            val id = "$providerIndex:${group.name}"
            when {
                inner.isEmpty() && group.emptyMessage == null -> Unit
                inner.size == 1 -> entries += ExpectedTab(
                    id, "${group.name}: ${inner.single().name}", group.priority, providerIndex, index++, inner.single(), group,
                )
                else -> entries += ExpectedTab(id, group.name, group.priority, providerIndex, index++, null, group)
            }
        }
    }
    val (low, others) = entries
        .sortedWith(compareBy<ExpectedTab>({ it.priority }, { it.providerIndex }, { it.indexInProvider }))
        .partition { it.priority == TabPriority.Low }
    return others + low
}

/** A `TabInfo` as the server sent it. */
internal class WireTab(val json: JsonObject) {
    val id: String = json.wireStr("id")
    val title: String = json.wireStr("title")
    val priority: TabPriority = TabPriority.valueOf(json.wireStr("priority"))
    val providerIndex: Int = json.wireInt("providerIndex")
    val indexInProvider: Int = json.wireInt("indexInProvider")

    /** The last order key; omitted on the wire when 0. Non-zero only for a tab that a remainder placeholder resolved. */
    val subIndex: Int = (json["subIndex"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int ?: 0
    val rowCount: Int = (json["rowCount"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int ?: 0
    val columnNames: List<String> = json.wireObjects("columns").map { it.wireStr("name") }
    val filterLabels: List<String> = json.wireObjects("filters").map { it.wireStr("label") }

    /** The inner tabs of a group, `null` for a plain tab. */
    val group: List<WireTab>? = (json["group"] as? JsonArray)?.map { WireTab(it.jsonObject) }
}

/** Requests the parity tests share, plus the failure assertion. */
internal object ParityWire {
    /** The error code of every application failure. */
    const val REQUEST_FAILED: Int = -32803

    /** The placeholders `hexana/tabs` lists, in the order the server sent them. */
    fun placeholders(client: LspTestClient, docId: String): List<JsonObject> =
        client.docRequest("hexana/tabs", docId, 60_000).okObject().wireObjects("placeholders")

    /**
     * `hexana/tabs`, then `hexana/tab` for each placeholder accepted by [only] (provider and remainder
     * placeholders expand to their tabs), sorted by the priority, provider index, index and sub-index the
     * server reports.
     */
    fun resolveTabs(client: LspTestClient, docId: String, only: (JsonObject) -> Boolean = { true }): List<WireTab> {
        val tabs = placeholders(client, docId).filter(only).flatMap { placeholder ->
            val reply = client.docRequest("hexana/tab", docId, 60_000) { put("placeholderId", placeholder.wireStr("id")) }
            reply.okObject().wireObjects("tabs").map { WireTab(it) }
        }
        return tabs.sortedWith(compareBy<WireTab>({ it.priority }, { it.providerIndex }, { it.indexInProvider }, { it.subIndex }))
    }

    /** Every row of [tabId], fetched in pages of [pageSize]. */
    fun fetchRows(client: LspTestClient, docId: String, tabId: String, rowCount: Int, pageSize: Int = 7): List<JsonObject> {
        val rows = ArrayList<JsonObject>(rowCount)
        var from = 0
        while (from < rowCount) {
            val reply = client.docRequest("hexana/tableRows", docId, 60_000) {
                put("tabId", tabId)
                put("from", from)
                put("count", pageSize)
            }.okObject()
            assertEquals(tabId, reply.wireStr("tabId"), "tabId echoed for page at $from")
            assertEquals(rowCount, reply.wireInt("rowCount"), "rowCount of $tabId")
            val page = reply.wireObjects("rows")
            assertEquals(minOf(pageSize, rowCount - from), page.size, "rows in the page at $from of $tabId")
            rows += page
            from += page.size
        }
        return rows
    }

    /** The client's `workspace/didChangeWatchedFiles` for [path]; [type] is 1 created, 2 changed, 3 deleted. */
    fun notifyWatched(client: LspTestClient, path: Path, type: Int) {
        client.notify(
            "workspace/didChangeWatchedFiles",
            buildJsonObject {
                putJsonArray("changes") {
                    add(
                        buildJsonObject {
                            put("uri", path.toUri().toString())
                            put("type", type)
                        },
                    )
                }
            },
        )
    }

    /** The `reason` of the next `hexana/documentChanged` for [docId]. */
    fun awaitDocumentChanged(client: LspTestClient, docId: String, timeoutMs: Long = 5_000): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            val message = client.awaitNotification("hexana/documentChanged", left.coerceAtLeast(1))
            val params = message.getValue("params").jsonObject
            if (params.wireStr("docId") == docId) return params.wireStr("reason")
        }
    }

    /** `hexana/readRange` for [length] bytes at [offset]. */
    fun read(client: LspTestClient, docId: String, offset: Long, length: Long): RpcReply =
        client.docRequest("hexana/readRange", docId) {
            put("offset", offset)
            put("length", length)
        }

    /** The decoded bytes of a successful `hexana/readRange` reply. */
    fun bytes(reply: RpcReply): ByteArray = Base64.getDecoder().decode(reply.okObject().wireStr("data"))

    /** [reply] is a -32803 RequestFailed error whose `data.kind` is [kind]. */
    fun assertFailed(reply: RpcReply, kind: String) {
        val error = reply.err()
        assertEquals(REQUEST_FAILED, error.code, "error code of $error")
        assertEquals(kind, error.kind, "error kind of $error")
    }
}

/**
 * Asserts that [row], as the server sent it, equals what [descriptor] gives for row [index] at top
 * level. The expected JSON is built from the wire description (text, tagged sort key, tooltip, tint,
 * selection, highlights, row tint, filter mask), not from production code.
 */
internal fun wireAssertRow(descriptor: TableTabDescriptor, index: Int, row: JsonObject, where: String) {
    val at = "$where row $index"
    val cells = row.getValue("cells").jsonArray
    assertEquals(descriptor.columns.size, cells.size, "$at: cell count")
    descriptor.columns.forEachIndexed { c, column ->
        val expected = column.cellProvider(index)
        val cell = cells[c].jsonObject
        val where2 = "$at column '${column.name}'"
        assertEquals(expected.representation, cell.wireStr("text"), "$where2: text")
        assertSortKey(expected, cell["sort"], where2)
        assertEquals(expected.tooltip, cell.wireOptStr("tooltip"), "$where2: tooltip")
        assertEquals(expected.tint?.name, cell.wireOptStr("tint"), "$where2: tint")
    }

    val selection = descriptor.rowSelectionProvider(index)
    val wireSelection = row.wireObjectOrNull("selection")
    if (selection == null) {
        assertNull(wireSelection, "$at: no selection expected")
    } else {
        assertNotNull(wireSelection, "$at: selection missing")
        assertEquals(selection.offset, wireSelection.wireLong("offset"), "$at: selection offset")
        assertEquals(selection.size, wireSelection.wireLong("size"), "$at: selection size")
    }

    val highlights = descriptor.rowHighlightRangesProvider?.invoke(index).orEmpty()
        .map { Triple(it.offset, it.size.toLong(), it.role.name) }
    val wireHighlights = row.wireObjects("highlights").map { Triple(it.wireLong("offset"), it.wireLong("size"), it.wireStr("role")) }
    assertEquals(highlights, wireHighlights, "$at: highlights")

    assertEquals(descriptor.rowTintProvider?.invoke(index)?.name, row.wireOptStr("tint"), "$at: row tint")

    val mask = descriptor.predefinedFilters.take(MAX_FILTERS).foldIndexed(0) { k, acc, filter ->
        if (filter.predicate(index)) acc or (1 shl k) else acc
    }
    val wireMask = (row["filterMask"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int ?: 0
    assertEquals(mask, wireMask, "$at: filterMask")
}

/** A tab sends at most this many predefined filters. */
private const val MAX_FILTERS = 31

private fun assertSortKey(cell: CellValue<*>, actual: JsonElement?, where: String) {
    val value = cell.value
    // The key is absent only when value is null or value == representation (Kotlin equality), so a
    // number shown as its own decimal text keeps its key and numeric order survives.
    if (value == null || value == cell.representation) {
        assertTrue(actual == null || actual is JsonNull, "$where: sort key must be absent, got $actual")
        return
    }
    val key = assertNotNull(actual?.takeIf { it !is JsonNull }, "$where: sort key missing for $value").jsonObject
    val tag = key.wireStr("t")
    val v = key.getValue("v").jsonPrimitive
    when (value) {
        is Int -> assertIntegerKey(tag, v, value.toLong(), where)
        is Short -> assertIntegerKey(tag, v, value.toLong(), where)
        is Byte -> assertIntegerKey(tag, v, value.toLong(), where)
        is Long -> assertDecimalKey("l", tag, v, value.toString(), where)
        is UInt -> assertDecimalKey("l", tag, v, value.toString(), where)
        is ULong -> assertDecimalKey("u", tag, v, value.toString(), where)
        is Double -> assertFloatingKey(tag, v, value, where)
        is Float -> assertFloatingKey(tag, v, value.toDouble(), where)
        is String -> {
            assertEquals("s", tag, "$where: sort tag")
            assertEquals(value, v.content, "$where: sort value")
        }
        is Boolean -> {
            assertEquals("b", tag, "$where: sort tag")
            assertEquals(value, v.boolean, "$where: sort value")
        }
        else -> {
            assertEquals("s", tag, "$where: sort tag of ${value::class}")
            assertEquals(value.toString(), v.content, "$where: sort value")
        }
    }
}

private fun assertIntegerKey(tag: String, v: JsonPrimitive, expected: Long, where: String) {
    assertEquals("i", tag, "$where: sort tag")
    assertFalse(v.isString, "$where: an Int key is a JSON number")
    assertEquals(expected, v.long, "$where: sort value")
}

private fun assertDecimalKey(expectedTag: String, tag: String, v: JsonPrimitive, expected: String, where: String) {
    assertEquals(expectedTag, tag, "$where: sort tag")
    assertTrue(v.isString, "$where: a Long/ULong key travels as a decimal string")
    assertEquals(expected, v.content, "$where: sort value")
}

private fun assertFloatingKey(tag: String, v: JsonPrimitive, expected: Double, where: String) {
    assertEquals("d", tag, "$where: sort tag")
    if (expected.isFinite()) {
        assertFalse(v.isString, "$where: a Double key is a JSON number")
        assertTrue(abs(v.double - expected) <= 1e-6 * maxOf(1.0, abs(expected)), "$where: sort value ${v.double} vs $expected")
    }
}
