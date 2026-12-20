package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.createBinaryProvider
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProviderRegistry
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every top-level table a real binary produces survives the wire, with the rows paged as the server pages them.
 * The registry is what IntelliJ and the webview render, so a tab added to it is covered without a new case.
 */
class TableWireFixtureRoundTripTest {
    private val pageSize = 7

    private fun fixture(path: String): Pair<ByteArray, String> =
        File("../parsing/native-fixtures/test-data/$path").let { it.readBytes() to it.name }

    private fun wasmFixture(): Pair<ByteArray, String> {
        val stream = TableWireFixtureRoundTripTest::class.java.classLoader.getResourceAsStream("wasmtime-tiny.wasm")
            ?: error("Test resource not found: wasmtime-tiny.wasm")
        return stream.readBytes() to "wasmtime-tiny.wasm"
    }

    private class Found(val id: String, val descriptor: TableTabDescriptor, val providerIndex: Int, val index: Int)

    /** The ordinary tabs and the inner tabs of grouped tabs of every registry provider, as the server resolves them. */
    private fun tabsOf(provider: BinaryProvider, fileName: String): List<Found> = buildList {
        val context = TableTabsContext(fileName = fileName)
        for ((providerIndex, p) in TableTabsProviderRegistry.providers.withIndex()) {
            val ordinary = p.tableTabs(provider, context)
            ordinary.forEachIndexed { i, d -> add(Found(RemoteTabIds.tab(providerIndex, d.name), d, providerIndex, i)) }
            p.groupedTabs(provider, context).forEachIndexed { g, group ->
                val groupId = RemoteTabIds.tab(providerIndex, group.name)
                group.innerTabs.forEach { d ->
                    add(Found(RemoteTabIds.inner(groupId, d.name), d, providerIndex, ordinary.size + g))
                }
            }
        }
    }

    private fun check(found: Found) {
        val original = found.descriptor
        val encoded = TableWire.encodeTabInfo(original, found.id, found.providerIndex, found.index)
        val info = Json.parseToJsonElement(encoded.toString()).jsonObject
        assertEquals(original.rowCount, info.getValue("rowCount").jsonPrimitive.content.toInt(), found.id)
        val rows = (0 until original.rowCount step pageSize).flatMap { from ->
            Json.parseToJsonElement(TableWire.encodeRows(original, from, pageSize).toString()).jsonArray.map { it.jsonObject }
        }
        assertEquals(original.rowCount, rows.size, found.id)
        val decoded = TableWire.decodeTable(info, rows)
        assertEquals(original.rowCount, decoded.rowCount, found.id)
        assertEquals(original.columns.map { it.name }, decoded.columns.map { it.name }, found.id)
        assertEquals(original.defaultSortColumn, decoded.defaultSortColumn, found.id)
        assertEquals(original.defaultSortAscending, decoded.defaultSortAscending, found.id)
        assertEquals(original.prologueText, decoded.prologueText, found.id)
        assertEquals(original.emptyMessage, decoded.emptyMessage, found.id)
        assertEquals(original.priority, decoded.priority, found.id)
        assertEquals(original.showIdColumn, decoded.showIdColumn, found.id)
        assertNull(decoded.childrenProvider, found.id)
        assertNull(decoded.treemapData, found.id)
        assertNull(decoded.rowDetailProvider, found.id)
        assertNull(decoded.rowAction, found.id)
        val filters = minOf(original.predefinedFilters.size, TableWire.MAX_FILTERS)
        assertEquals(filters, decoded.predefinedFilters.size, found.id)
        for (row in 0 until original.rowCount) {
            val where = "${found.id} row $row"
            for ((c, column) in original.columns.withIndex()) {
                val a = column.cellProvider(row)
                val b = decoded.columns[c].cellProvider(row)
                assertEquals(a.representation, b.representation, "$where column ${column.name}")
                assertEquals(a.tooltip, b.tooltip, "$where tooltip")
                assertEquals(a.tint, b.tint, "$where tint")
                assertSameSortValue(a.value, b.value, "$where column ${column.name}")
            }
            assertEquals(original.rowSelectionProvider(row)?.offset, decoded.rowSelectionProvider(row)?.offset, "$where selection")
            assertEquals(original.rowSelectionProvider(row)?.size, decoded.rowSelectionProvider(row)?.size, "$where selection")
            assertEquals(
                original.rowHighlightRangesProvider?.invoke(row).orEmpty().map { Triple(it.offset, it.size, it.role) },
                decoded.rowHighlightRangesProvider?.invoke(row).orEmpty().map { Triple(it.offset, it.size, it.role) },
                "$where highlights",
            )
            assertEquals(original.rowTintProvider?.invoke(row), decoded.rowTintProvider?.invoke(row), "$where row tint")
            for (k in 0 until filters) {
                assertEquals(
                    original.predefinedFilters[k].predicate(row),
                    decoded.predefinedFilters[k].predicate(row),
                    "$where filter $k",
                )
            }
        }
    }

    /** What sorting reads: a number stays a number of the same value, text and booleans stay equal. */
    private fun assertSameSortValue(original: Any?, decoded: Any?, where: String) {
        when (original) {
            null -> Unit
            is Byte, is Short, is Int, is Long -> assertEquals((original as Number).toLong(), (decoded as? Number)?.toLong(), where)
            is UInt -> assertEquals(original.toLong(), (decoded as? Number)?.toLong(), where)
            is ULong -> assertEquals(original, decoded, where)
            is Float, is Double -> assertEquals((original as Number).toDouble(), (decoded as? Number)?.toDouble(), where)
            is String, is Boolean -> assertEquals(original, decoded, where)
            else -> Unit
        }
    }

    private fun checkFile(bytes: ByteArray, name: String, expectAtLeast: Int) {
        val provider = createBinaryProvider(bytes.toCommonByteBuffer(), name)
        val tabs = tabsOf(provider, name)
        assertTrue(tabs.size >= expectAtLeast, "$name yields ${tabs.size} tabs")
        tabs.forEach(::check)
    }

    @Test
    fun anElfBinarysTabsSurviveTheWire() {
        val (bytes, name) = fixture("elf/sample.elf")
        checkFile(bytes, name, expectAtLeast = 3)
    }

    @Test
    fun anElfSharedObjectsTabsSurviveTheWire() {
        val (bytes, name) = fixture("elf/libsample.so")
        checkFile(bytes, name, expectAtLeast = 3)
    }

    @Test
    fun aPortableExecutablesTabsSurviveTheWire() {
        val (bytes, name) = fixture("pe/sample-clr.exe")
        checkFile(bytes, name, expectAtLeast = 3)
    }

    @Test
    fun aWasmModulesTabsSurviveTheWire() {
        val (bytes, name) = wasmFixture()
        checkFile(bytes, name, expectAtLeast = 3)
    }
}
