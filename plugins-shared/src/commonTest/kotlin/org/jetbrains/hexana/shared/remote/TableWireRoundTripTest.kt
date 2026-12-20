package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.ColumnWidth
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.HexRange
import org.jetbrains.hexana.shared.HexRangeRole
import org.jetbrains.hexana.shared.PredefinedFilter
import org.jetbrains.hexana.shared.PrologueActionDescriptor
import org.jetbrains.hexana.shared.RowActionDescriptor
import org.jetbrains.hexana.shared.RowContextMenuItemDescriptor
import org.jetbrains.hexana.shared.RowDetailData
import org.jetbrains.hexana.shared.RowMenuEntry
import org.jetbrains.hexana.shared.RowSelectionData
import org.jetbrains.hexana.shared.RowTint
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.TableTabChildRows
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TreemapData
import org.jetbrains.hexana.shared.TreemapNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Encode, send as JSON text, decode: the decoded descriptor shows the same top-level table as the original,
 * for every field that travels. A failure here means a host renders a tab differently from the server's.
 */
class TableWireRoundTripTest {
    private val counts = listOf(9, 100, 10, 1, 25, 3, 1000)
    private val base = 3_000_000_000L

    /** A table with a value of every kind of travelling field, 7 rows, three predefined filters. */
    private fun sample(rowCount: Int = 7, filters: Int = 3): TableTabDescriptor = TableTabDescriptor(
        name = "Sample",
        columns = listOf(
            ColumnDescriptor("Name", ColumnWidth.Fill(0.4f)) { i ->
                CellValue(
                    value = "sym$i",
                    tooltip = if (i % 3 == 0) "tip $i" else null,
                    tint = if (i == 2) RowTint.Warning else null,
                )
            },
            ColumnDescriptor("Offset", ColumnWidth.Measured("0x00000000")) { i ->
                CellValue(value = base + i * 16L, representation = "0x" + (base + i * 16L).toString(16))
            },
            ColumnDescriptor("Count", ColumnWidth.MeasuredMin("0000")) { i -> CellValue(counts[i % counts.size]) },
            ColumnDescriptor("Big", ColumnWidth.Fill()) { i -> CellValue(ULong.MAX_VALUE - i.toULong(), representation = "big$i") },
        ),
        rowCount = rowCount,
        defaultSortColumn = 1,
        defaultSortAscending = false,
        rowSelectionProvider = { i -> if (i % 4 == 3) null else RowSelectionData(base + i * 16L, 16L) },
        prologueText = "A prologue",
        emptyMessage = "Nothing here",
        alwaysShowSearch = true,
        searchPlaceholder = "Find a symbol",
        showIdColumn = false,
        priority = TabPriority.Medium,
        rowHighlightRangesProvider = { i ->
            if (i % 2 == 0) {
                listOf(HexRange(base + i * 100L, 4), HexRange(base + i * 100L + 8, 16, HexRangeRole.SECONDARY))
            } else {
                emptyList()
            }
        },
        predefinedFilters = List(filters) { k ->
            PredefinedFilter("Filter $k") { row -> (row + k) % 3 == 0 || (k == 2 && row > 4) }
        },
        defaultFilterShowAll = true,
        rowTintProvider = { i -> if (i == 3) RowTint.Modified else null },
    )

    private fun wire(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun encode(descriptor: TableTabDescriptor, id: String = "4:Sample", providerIndex: Int = 4, index: Int = 2) =
        wire(TableWire.encodeTabInfo(descriptor, id, providerIndex, index).toString())

    private fun rowsOf(descriptor: TableTabDescriptor, from: Int = 0, count: Int = descriptor.rowCount): List<JsonObject> =
        Json.parseToJsonElement(TableWire.encodeRows(descriptor, from, count).toString()).jsonArray.map { it.jsonObject }

    private fun roundTrip(descriptor: TableTabDescriptor): TableTabDescriptor =
        TableWire.decodeTable(encode(descriptor), rowsOf(descriptor))

    /** The original's top-level table equals the decoded one, field by field. */
    private fun assertSameTable(original: TableTabDescriptor, decoded: TableTabDescriptor) {
        assertEquals(original.name, decoded.name)
        assertEquals(original.rowCount, decoded.rowCount)
        assertEquals(original.columns.map { it.name }, decoded.columns.map { it.name })
        original.columns.zip(decoded.columns).forEach { (a, b) -> assertSameWidth(a.widthBehavior, b.widthBehavior, a.name) }
        assertEquals(original.defaultSortColumn, decoded.defaultSortColumn)
        assertEquals(original.defaultSortAscending, decoded.defaultSortAscending)
        assertEquals(original.prologueText, decoded.prologueText)
        assertEquals(original.emptyMessage, decoded.emptyMessage)
        assertEquals(original.alwaysShowSearch, decoded.alwaysShowSearch)
        assertEquals(original.searchPlaceholder, decoded.searchPlaceholder)
        assertEquals(original.showIdColumn, decoded.showIdColumn)
        assertEquals(original.priority, decoded.priority)
        assertEquals(original.defaultFilterShowAll, decoded.defaultFilterShowAll)
        val filters = minOf(original.predefinedFilters.size, TableWire.MAX_FILTERS)
        assertEquals(original.predefinedFilters.take(filters).map { it.label }, decoded.predefinedFilters.map { it.label })
        for (row in 0 until original.rowCount) {
            for ((c, column) in original.columns.withIndex()) {
                val a = column.cellProvider(row)
                val b = decoded.columns[c].cellProvider(row)
                assertEquals(a.representation, b.representation, "text of row $row column ${column.name}")
                assertEquals(a.tooltip, b.tooltip, "tooltip of row $row column ${column.name}")
                assertEquals(a.tint, b.tint, "tint of row $row column ${column.name}")
            }
            val selection = original.rowSelectionProvider(row)
            val decodedSelection = decoded.rowSelectionProvider(row)
            assertEquals(selection?.offset, decodedSelection?.offset, "selection offset of row $row")
            assertEquals(selection?.size, decodedSelection?.size, "selection size of row $row")
            val highlights = original.rowHighlightRangesProvider?.invoke(row).orEmpty()
            val decodedHighlights = decoded.rowHighlightRangesProvider?.invoke(row).orEmpty()
            assertEquals(
                highlights.map { Triple(it.offset, it.size, it.role) },
                decodedHighlights.map { Triple(it.offset, it.size, it.role) },
                "highlights of row $row",
            )
            assertEquals(original.rowTintProvider?.invoke(row), decoded.rowTintProvider?.invoke(row), "tint of row $row")
            for (k in 0 until filters) {
                assertEquals(
                    original.predefinedFilters[k].predicate(row),
                    decoded.predefinedFilters[k].predicate(row),
                    "filter $k of row $row",
                )
            }
        }
    }

    private fun assertSameWidth(a: ColumnWidth, b: ColumnWidth, column: String) {
        when (a) {
            is ColumnWidth.Fill -> assertEquals(a.fraction, assertIs<ColumnWidth.Fill>(b, column).fraction, column)
            is ColumnWidth.Measured -> assertEquals(a.sample, assertIs<ColumnWidth.Measured>(b, column).sample, column)
            is ColumnWidth.MeasuredMin -> assertEquals(a.sample, assertIs<ColumnWidth.MeasuredMin>(b, column).sample, column)
        }
    }

    @Test
    fun aTableSurvivesTheWire() {
        val original = sample()
        assertSameTable(original, roundTrip(original))
    }

    @Test
    fun theTabInfoCarriesItsOrderingAndId() {
        val info = encode(sample())
        assertEquals("4:Sample", info.getValue("id").jsonPrimitive.content)
        assertEquals("Sample", info.getValue("title").jsonPrimitive.content)
        assertEquals("Medium", info.getValue("priority").jsonPrimitive.content)
        assertEquals(4, info.getValue("providerIndex").jsonPrimitive.int)
        assertEquals(2, info.getValue("indexInProvider").jsonPrimitive.int)
        assertEquals(7, info.getValue("rowCount").jsonPrimitive.int)
    }

    @Test
    fun columnWidthsTravelAsKindAndSampleOrFraction() {
        val columns = encode(sample()).getValue("columns").jsonArray.map { it.jsonObject }
        val widthKinds = columns.map { it.getValue("width").jsonObject.getValue("kind").jsonPrimitive.content }
        assertEquals(listOf("fill", "measured", "measuredMin", "fill"), widthKinds)
        assertEquals("0x00000000", columns[1].getValue("width").jsonObject.getValue("sample").jsonPrimitive.content)
        assertEquals("0000", columns[2].getValue("width").jsonObject.getValue("sample").jsonPrimitive.content)
    }

    @Test
    fun aRowOfTheWireHasItsCellsSelectionAndFilterMask() {
        val original = sample()
        val row = rowsOf(original, from = 1, count = 1).single()
        assertEquals(original.columns.size, row.getValue("cells").jsonArray.size)
        val selection = row.getValue("selection").jsonObject
        assertEquals((base + 16).toString(), selection.getValue("offset").jsonPrimitive.content.substringBefore('.'))
        var expected = 0
        original.predefinedFilters.forEachIndexed { k, f -> if (f.predicate(1)) expected = expected or (1 shl k) }
        assertEquals(expected, row.getValue("filterMask").jsonPrimitive.int)
    }

    @Test
    fun aRowWithoutSelectionOrTintSendsNone() {
        val row = rowsOf(sample(), from = 3, count = 1).single()
        assertFalse("selection" in row && row.getValue("selection") !is kotlinx.serialization.json.JsonNull)
        assertEquals("Modified", row.getValue("tint").jsonPrimitive.content)
        val plain = rowsOf(sample(), from = 5, count = 1).single()
        assertTrue("tint" !in plain || plain.getValue("tint") is kotlinx.serialization.json.JsonNull)
    }

    @Test
    fun anOffsetPastTwoGibIsExactOnTheWire() {
        val original = sample()
        val decoded = roundTrip(original)
        assertEquals(base + 16, decoded.rowSelectionProvider(1)?.offset)
        assertTrue(base > Int.MAX_VALUE)
    }

    @Test
    fun aLongColumnKeepsItsValueForSorting() {
        val decoded = roundTrip(sample())
        for (row in 0 until 7) {
            val value = decoded.columns[1].cellProvider(row).value
            assertIs<Long>(value)
            assertEquals(base + row * 16L, value)
        }
    }

    @Test
    fun aULongColumnKeepsItsValueForSorting() {
        val decoded = roundTrip(sample())
        for (row in 0 until 7) {
            val value = decoded.columns[3].cellProvider(row).value
            assertIs<ULong>(value)
            assertEquals(ULong.MAX_VALUE - row.toULong(), value)
        }
    }

    @Test
    fun aNumberShownAsItsOwnTextStillSortsAsANumber() {
        // 9, 100, 10: a decoder that fell back to the shown text would order these "10" < "100" < "9".
        val decoded = roundTrip(sample())
        val values = (0 until 7).map { decoded.columns[2].cellProvider(it).value }
        val order = values.indices.sortedWith { a, b -> compareForSort(values[a], values[b]) }
        assertEquals(counts.indices.sortedBy { counts[it] }, order)
    }

    private fun compareForSort(a: Any?, b: Any?): Int = when {
        a is Number && b is Number -> a.toDouble().compareTo(b.toDouble())
        a is String && b is String -> a.compareTo(b)
        else -> 0
    }

    @Test
    fun pagesOfRowsDecodeLikeTheWholeTable() {
        val original = sample()
        val info = encode(original)
        val pages = (0 until original.rowCount step 3).flatMap { from -> rowsOf(original, from, 3) }
        assertEquals(7, pages.size)
        assertSameTable(original, TableWire.decodeTable(info, pages))
    }

    @Test
    fun theLastPageIsClippedAndAPageBeyondTheEndIsEmpty() {
        val original = sample()
        assertEquals(2, rowsOf(original, from = 5, count = 100).size)
        assertEquals(0, rowsOf(original, from = 7, count = 10).size)
        assertEquals(0, rowsOf(original, from = 100, count = 10).size)
    }

    @Test
    fun theDecodedRowCountIsTheRowsLoaded() {
        val original = sample()
        val partial = TableWire.decodeTable(encode(original), rowsOf(original, from = 0, count = 3))
        assertEquals(3, partial.rowCount)
        assertEquals("sym2", partial.columns[0].cellProvider(2).representation)
    }

    @Test
    fun aTableWithNoRowsKeepsItsEmptyMessage() {
        val original = sample(rowCount = 0)
        val decoded = roundTrip(original)
        assertEquals(0, decoded.rowCount)
        assertEquals("Nothing here", decoded.emptyMessage)
        assertSameTable(original, decoded)
    }

    @Test
    fun theIdColumnSortSentinelSurvives() {
        val original = TableTabDescriptor("Ids", sample().columns, rowCount = 2, defaultSortColumn = TableTabDescriptor.ID_COLUMN)
        assertEquals(TableTabDescriptor.ID_COLUMN, roundTrip(original).defaultSortColumn)
        val unsorted = TableTabDescriptor("Plain", sample().columns, rowCount = 2)
        assertNull(roundTrip(unsorted).defaultSortColumn)
        assertTrue(roundTrip(unsorted).defaultSortAscending)
    }

    @Test
    fun onlyTheFirst31FiltersTravel() {
        val original = sample(filters = 40)
        val info = encode(original)
        assertEquals(TableWire.MAX_FILTERS, info.getValue("filters").jsonArray.size)
        assertEquals(31, TableWire.MAX_FILTERS)
        val decoded = TableWire.decodeTable(info, rowsOf(original))
        assertEquals(31, decoded.predefinedFilters.size)
        assertSameTable(original, decoded)
    }

    @Test
    fun theThirtyFirstFilterFitsInThePositiveMask() {
        val original = TableTabDescriptor(
            "Many",
            sample().columns,
            rowCount = 2,
            predefinedFilters = List(31) { k -> PredefinedFilter("F$k") { true } },
        )
        val row = rowsOf(original, 0, 1).single()
        assertEquals(Int.MAX_VALUE, row.getValue("filterMask").jsonPrimitive.int)
    }

    @Test
    fun whatDoesNotTravelComesBackNullOrEmpty() {
        val columns = sample().columns
        val original = TableTabDescriptor(
            name = "Rich",
            columns = columns,
            rowCount = 3,
            rowAction = RowActionDescriptor("Run", { "run" }, {}),
            contextMenuItems = listOf(RowContextMenuItemDescriptor({ "Copy" }, {})),
            rowClickAction = {},
            rowDoubleClickAction = {},
            dynamicContextMenuProvider = { listOf(RowMenuEntry("Go") {}) },
            prologueText = "Text",
            prologueActions = listOf(PrologueActionDescriptor("Open") {}),
            childrenProvider = { TableTabChildRows(columns, 2) },
            treemapData = TreemapData(TreemapNode("root", 10), 10),
            rowDetailProvider = { RowDetailData("Detail", byteArrayOf(1)) },
        )
        val decoded = roundTrip(original)
        assertNull(decoded.rowAction)
        assertEquals(emptyList(), decoded.contextMenuItems)
        assertNull(decoded.rowClickAction)
        assertNull(decoded.rowDoubleClickAction)
        assertNull(decoded.dynamicContextMenuProvider)
        assertEquals(emptyList(), decoded.prologueActions)
        assertNull(decoded.childrenProvider)
        assertNull(decoded.treemapData)
        assertNull(decoded.rowDetailProvider)
        assertEquals("Text", decoded.prologueText)
    }

    @Test
    fun aMissingProviderDecodesToNoSelectionAndNoHighlights() {
        val original = TableTabDescriptor("Bare", sample().columns, rowCount = 2)
        val decoded = roundTrip(original)
        assertNull(decoded.rowSelectionProvider(0))
        assertEquals(emptyList(), decoded.rowHighlightRangesProvider?.invoke(0).orEmpty())
        assertNull(decoded.rowTintProvider?.invoke(0))
        assertEquals(emptyList(), decoded.predefinedFilters)
    }

    // ---- grouped tabs -------------------------------------------------------------------------

    private fun inner(name: String, rows: Int = 2) = TableTabDescriptor(name, sample().columns, rowCount = rows)

    @Test
    fun aGroupHasItsInnerTabsUnderDerivedIds() {
        val group = GroupedTableTabDescriptor("Debug", listOf(inner("Info"), inner("Line")), priority = TabPriority.Medium)
        val info = wire(assertNotNull(TableWire.encodeGroupInfo(group, "1:Debug", 1, 5)).toString())
        assertEquals("1:Debug", info.getValue("id").jsonPrimitive.content)
        assertEquals("Debug", info.getValue("title").jsonPrimitive.content)
        assertEquals("Medium", info.getValue("priority").jsonPrimitive.content)
        assertEquals(1, info.getValue("providerIndex").jsonPrimitive.int)
        assertEquals(5, info.getValue("indexInProvider").jsonPrimitive.int)
        val inners = info.getValue("group").jsonArray.map { it.jsonObject }
        assertEquals(listOf("1:Debug/Info", "1:Debug/Line"), inners.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(listOf("Info", "Line"), inners.map { it.getValue("title").jsonPrimitive.content })
    }

    @Test
    fun aGroupWithOneInnerTabIsTitledGroupColonInner() {
        val group = GroupedTableTabDescriptor("Debug", listOf(inner("Info")))
        val info = wire(assertNotNull(TableWire.encodeGroupInfo(group, "1:Debug", 1, 5)).toString())
        assertEquals("Debug: Info", info.getValue("title").jsonPrimitive.content)
        assertEquals("1:Debug", info.getValue("id").jsonPrimitive.content)
    }

    @Test
    fun anInnerTabSurvivesTheWire() {
        val original = inner("Info", rows = 5)
        val group = GroupedTableTabDescriptor("Debug", listOf(original, inner("Line")))
        val info = wire(assertNotNull(TableWire.encodeGroupInfo(group, "1:Debug", 1, 5)).toString())
        val innerInfo = info.getValue("group").jsonArray.first().jsonObject
        val decoded = TableWire.decodeTable(innerInfo, rowsOf(original))
        assertSameTable(original, decoded)
    }

    @Test
    fun anEmptyGroupWithAMessageIsKeptWithTheMessage() {
        val group = GroupedTableTabDescriptor("Debug", emptyList(), emptyMessage = "No debug info")
        val info = wire(assertNotNull(TableWire.encodeGroupInfo(group, "1:Debug", 1, 5)).toString())
        assertEquals("Debug", info.getValue("title").jsonPrimitive.content)
        assertEquals("No debug info", info.getValue("emptyMessage").jsonPrimitive.content)
        val inners = info["group"] as? JsonArray
        assertTrue(inners == null || inners.isEmpty())
    }

    @Test
    fun anEmptyGroupWithoutAMessageIsNoTab() {
        assertNull(TableWire.encodeGroupInfo(GroupedTableTabDescriptor("Debug", emptyList()), "1:Debug", 1, 5))
    }
}
