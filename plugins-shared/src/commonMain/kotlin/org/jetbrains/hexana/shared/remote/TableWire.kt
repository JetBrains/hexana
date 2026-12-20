package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.ColumnWidth
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.HexRange
import org.jetbrains.hexana.shared.HexRangeRole
import org.jetbrains.hexana.shared.PredefinedFilter
import org.jetbrains.hexana.shared.RowSelectionData
import org.jetbrains.hexana.shared.RowTint
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.TableTabDescriptor

/**
 * The wire form of table tabs for hosts that render tabs computed elsewhere (the VS Code webview
 * over the Hexana language server). Only the evaluated top-level output of a descriptor travels,
 * never a closure; [decodeTable] rebuilds a [TableTabDescriptor] that renders the same rows.
 *
 * Shapes (JSON):
 * - `TabInfo {id, title, group?: [TabInfo], priority, providerIndex, indexInProvider, rowCount, columns: [{name,
 *   width}], defaultSortColumn?, defaultSortAscending, prologueText?, emptyMessage?, alwaysShowSearch,
 *   searchPlaceholder?, showIdColumn, defaultFilterShowAll, filters: [{label}]}`
 * - `RowWire {cells: [CellWire], selection?: {offset, size}, highlights?: [{offset, size, role}], tint?, filterMask}`
 * - `CellWire {text, sort?: SortKey, tooltip?, tint?}`
 * - `SortKey {t, v}`: `i` Int/Short/Byte, `l` Long/UInt (decimal string), `u` ULong (decimal string),
 *   `d` Double/Float, `s` String, `b` Boolean.
 */
object TableWire {
    /** At most this many predefined filters travel, one bit of `filterMask` each. */
    const val MAX_FILTERS: Int = 31

    /** `TabInfo` of an ordinary tab. [subIndex] is the last order key ([TabOrderKey]); `0` is not sent. */
    fun encodeTabInfo(
        descriptor: TableTabDescriptor,
        id: String,
        providerIndex: Int,
        indexInProvider: Int,
        subIndex: Int = 0,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("title", descriptor.name)
        put("priority", descriptor.priority.name)
        put("providerIndex", providerIndex)
        put("indexInProvider", indexInProvider)
        if (subIndex != 0) put("subIndex", subIndex)
        put("rowCount", descriptor.rowCount)
        put("columns", buildJsonArray {
            descriptor.columns.forEach { column ->
                add(buildJsonObject {
                    put("name", column.name)
                    put("width", encodeWidth(column.widthBehavior))
                })
            }
        })
        descriptor.defaultSortColumn?.let { put("defaultSortColumn", it) }
        put("defaultSortAscending", descriptor.defaultSortAscending)
        descriptor.prologueText?.let { put("prologueText", it) }
        descriptor.emptyMessage?.let { put("emptyMessage", it) }
        put("alwaysShowSearch", descriptor.alwaysShowSearch)
        descriptor.searchPlaceholder?.let { put("searchPlaceholder", it) }
        put("showIdColumn", descriptor.showIdColumn)
        put("defaultFilterShowAll", descriptor.defaultFilterShowAll)
        put("filters", buildJsonArray {
            descriptor.predefinedFilters.take(MAX_FILTERS).forEach { filter ->
                add(buildJsonObject { put("label", filter.label) })
            }
        })
    }

    /**
     * `TabInfo` of a grouped tab, with its inner tabs in `group` (ids `"<id>/<inner name>"`).
     * The title is `"<group>: <inner>"` when there is exactly one inner tab. `null` when the group has
     * no inner tabs and no empty message, as `HexanaPanel` then shows no tab. [subIndex] as in [encodeTabInfo].
     */
    fun encodeGroupInfo(
        group: GroupedTableTabDescriptor,
        id: String,
        providerIndex: Int,
        indexInProvider: Int,
        subIndex: Int = 0,
    ): JsonObject? {
        val inner = group.innerTabs
        if (inner.isEmpty() && group.emptyMessage == null) return null
        val title = if (inner.size == 1) "${group.name}: ${inner.single().name}" else group.name
        return buildJsonObject {
            put("id", id)
            put("title", title)
            put("group", buildJsonArray {
                inner.forEach { add(encodeTabInfo(it, RemoteTabIds.inner(id, it.name), providerIndex, indexInProvider, subIndex)) }
            })
            put("priority", group.priority.name)
            put("providerIndex", providerIndex)
            put("indexInProvider", indexInProvider)
            if (subIndex != 0) put("subIndex", subIndex)
            put("rowCount", 0)
            put("columns", JsonArray(emptyList()))
            put("defaultSortAscending", true)
            group.emptyMessage?.let { put("emptyMessage", it) }
            put("alwaysShowSearch", false)
            put("showIdColumn", true)
            put("defaultFilterShowAll", false)
            put("filters", JsonArray(emptyList()))
        }
    }

    /** `RowWire`s of rows `[from, min(from + count, rowCount))`. */
    fun encodeRows(descriptor: TableTabDescriptor, from: Int, count: Int): JsonArray {
        val end = minOf(descriptor.rowCount.toLong(), from.toLong() + count).toInt()
        val filters = descriptor.predefinedFilters.take(MAX_FILTERS)
        val highlightsProvider = descriptor.rowHighlightRangesProvider
        return buildJsonArray {
            for (row in from.coerceAtLeast(0) until end) {
                add(buildJsonObject {
                    put("cells", buildJsonArray {
                        descriptor.columns.forEach { column -> add(encodeCell(column.cellProvider(row))) }
                    })
                    descriptor.rowSelectionProvider(row)?.let { selection ->
                        put("selection", buildJsonObject {
                            put("offset", selection.offset)
                            put("size", selection.size)
                        })
                    }
                    // Present (possibly empty) whenever the descriptor has a provider: an empty list clears the
                    // highlight, while a missing provider means the single-range selection path.
                    if (highlightsProvider != null) {
                        put("highlights", buildJsonArray {
                            highlightsProvider(row).forEach { range ->
                                add(buildJsonObject {
                                    put("offset", range.offset)
                                    put("size", range.size)
                                    put("role", range.role.name)
                                })
                            }
                        })
                    }
                    descriptor.rowTintProvider?.invoke(row)?.let { put("tint", it.name) }
                    var mask = 0
                    filters.forEachIndexed { k, filter -> if (filter.predicate(row)) mask = mask or (1 shl k) }
                    put("filterMask", mask)
                })
            }
        }
    }

    /** The `SortKey` of a cell, or `null` when [value] is null or its string form equals [representation]. */
    fun encodeSortKey(value: Any?, representation: String): JsonObject? {
        if (value == null || value == representation) return null
        val (tag, encoded) = when (value) {
            // On Kotlin/JS every number passes `is Int`, so one that is not an Int has to be caught first.
            is Double if !value.fitsInt() -> "d" to JsonPrimitive(value)
            is Float if !value.toDouble().fitsInt() -> "d" to JsonPrimitive(value.toDouble())
            is Int -> "i" to JsonPrimitive(value)
            is Short -> "i" to JsonPrimitive(value.toInt())
            is Byte -> "i" to JsonPrimitive(value.toInt())
            // JSON numbers are doubles on the TypeScript relay, so 64-bit values travel as decimal strings.
            is Long -> "l" to JsonPrimitive(value.toString())
            is UInt -> "l" to JsonPrimitive(value.toLong().toString())
            is ULong -> "u" to JsonPrimitive(value.toString())
            is Double -> "d" to JsonPrimitive(value)
            is Float -> "d" to JsonPrimitive(value.toDouble())
            is String -> "s" to JsonPrimitive(value)
            is Boolean -> "b" to JsonPrimitive(value)
            else -> "s" to JsonPrimitive(value.toString())
        }
        return buildJsonObject {
            put("t", tag)
            put("v", encoded)
        }
    }

    /** The original Kotlin value of a `SortKey`; `null` for a `null` key. */
    fun decodeSortKey(key: JsonObject?): Any? {
        if (key == null) return null
        val v = key.getValue("v").jsonPrimitive
        return when (val tag = key.getValue("t").jsonPrimitive.content) {
            "i" -> v.int
            "l" -> v.content.toLong()
            "u" -> v.content.toULong()
            "d" -> v.double
            "s" -> v.content
            "b" -> v.boolean
            else -> error("Unknown sort key tag: $tag")
        }
    }

    /**
     * A descriptor over a decoded `TabInfo` (an ordinary tab, or one inner tab of a group) and its
     * loaded `RowWire`s. `rowCount` is `rows.size`. The fields that do not travel are null or empty.
     */
    fun decodeTable(tabInfo: JsonObject, rows: List<JsonObject>): TableTabDescriptor {
        val decoded = rows.map(::decodeRow)
        val columns = tabInfo.array("columns").mapIndexed { c, element ->
            val column = element.jsonObject
            ColumnDescriptor(
                name = column.getValue("name").jsonPrimitive.content,
                widthBehavior = decodeWidth(column.getValue("width").jsonObject),
            ) { row -> decoded[row].cells[c] }
        }
        val filters = tabInfo.array("filters").mapIndexed { k, element ->
            val bit = 1 shl k
            PredefinedFilter(element.jsonObject.getValue("label").jsonPrimitive.content) { row ->
                decoded[row].filterMask and bit != 0
            }
        }
        val hasHighlights = decoded.any { it.highlights != null }
        val hasTints = decoded.any { it.tint != null }
        return TableTabDescriptor(
            name = tabInfo.getValue("title").jsonPrimitive.content,
            columns = columns,
            rowCount = decoded.size,
            defaultSortColumn = tabInfo.optString("defaultSortColumn")?.toInt(),
            defaultSortAscending = tabInfo.getValue("defaultSortAscending").jsonPrimitive.boolean,
            rowSelectionProvider = { row -> decoded[row].selection },
            prologueText = tabInfo.optString("prologueText"),
            emptyMessage = tabInfo.optString("emptyMessage"),
            alwaysShowSearch = tabInfo.getValue("alwaysShowSearch").jsonPrimitive.boolean,
            searchPlaceholder = tabInfo.optString("searchPlaceholder"),
            showIdColumn = tabInfo.getValue("showIdColumn").jsonPrimitive.boolean,
            priority = TabPriority.valueOf(tabInfo.getValue("priority").jsonPrimitive.content),
            rowHighlightRangesProvider = if (hasHighlights) { row -> decoded[row].highlights.orEmpty() } else null,
            predefinedFilters = filters,
            defaultFilterShowAll = tabInfo.getValue("defaultFilterShowAll").jsonPrimitive.boolean,
            rowTintProvider = if (hasTints) { row -> decoded[row].tint } else null,
        )
    }

    private class DecodedRow(
        val cells: List<CellValue<*>>,
        val selection: RowSelectionData?,
        val highlights: List<HexRange>?,
        val tint: RowTint?,
        val filterMask: Int,
    )

    private fun decodeRow(row: JsonObject): DecodedRow = DecodedRow(
        cells = row.array("cells").map { decodeCell(it.jsonObject) },
        selection = row.optObject("selection")?.let {
            RowSelectionData(it.longOf("offset"), it.longOf("size"))
        },
        highlights = (row["highlights"] as? JsonArray)?.map { element ->
            val range = element.jsonObject
            HexRange(
                range.longOf("offset"),
                range.longOf("size").toInt(),
                HexRangeRole.valueOf(range.getValue("role").jsonPrimitive.content),
            )
        },
        tint = row.optString("tint")?.let(RowTint::valueOf),
        filterMask = row.getValue("filterMask").jsonPrimitive.int,
    )

    private fun encodeCell(cell: CellValue<*>): JsonObject = buildJsonObject {
        put("text", cell.representation)
        encodeSortKey(cell.value, cell.representation)?.let { put("sort", it) }
        cell.tooltip?.let { put("tooltip", it) }
        cell.tint?.let { put("tint", it.name) }
    }

    private fun decodeCell(cell: JsonObject): CellValue<*> {
        val text = cell.getValue("text").jsonPrimitive.content
        return CellValue(
            value = decodeSortKey(cell.optObject("sort")) ?: text,
            representation = text,
            tooltip = cell.optString("tooltip"),
            tint = cell.optString("tint")?.let(RowTint::valueOf),
        )
    }

    private fun encodeWidth(width: ColumnWidth): JsonObject = buildJsonObject {
        when (width) {
            is ColumnWidth.Fill -> {
                put("kind", "fill")
                put("fraction", width.fraction)
            }
            is ColumnWidth.Measured -> {
                put("kind", "measured")
                put("sample", width.sample)
            }
            is ColumnWidth.MeasuredMin -> {
                put("kind", "measuredMin")
                put("sample", width.sample)
            }
        }
    }

    private fun decodeWidth(width: JsonObject): ColumnWidth = when (val kind = width.getValue("kind").jsonPrimitive.content) {
        "fill" -> ColumnWidth.Fill(width.getValue("fraction").jsonPrimitive.float)
        "measured" -> ColumnWidth.Measured(width.getValue("sample").jsonPrimitive.content)
        "measuredMin" -> ColumnWidth.MeasuredMin(width.getValue("sample").jsonPrimitive.content)
        else -> error("Unknown column width kind: $kind")
    }

    private fun Double.fitsInt(): Boolean = this % 1.0 == 0.0 && this >= Int.MIN_VALUE && this <= Int.MAX_VALUE

    private fun JsonObject.array(name: String): JsonArray = (this[name] as? JsonArray) ?: JsonArray(emptyList())

    private fun JsonObject.optObject(name: String): JsonObject? = this[name] as? JsonObject

    private fun JsonObject.optString(name: String): String? = (this[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    /** A JSON number that may have passed through a JavaScript relay, which can print `16` as `16.0`. */
    private fun JsonObject.longOf(name: String): Long {
        val content = getValue(name).jsonPrimitive.content
        return content.toLongOrNull() ?: content.toDouble().toLong()
    }
}
