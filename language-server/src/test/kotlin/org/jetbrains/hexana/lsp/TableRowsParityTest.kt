package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.shared.TableTabDescriptor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every row of every tab, fetched by `hexana/tableRows` in pages of 7, decodes to what the in-process
 * descriptor gives for its top-level rows: cells (text, sort key, tooltip, tint), selection, highlights,
 * row tint and filter mask.
 */
class TableRowsParityTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-rows")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    /** One table the server serves: its wire id, the in-process descriptor and the tab info it was described by. */
    private class Leaf(val tabId: String, val descriptor: TableTabDescriptor, val info: WireTab)

    private fun leavesOf(expected: ExpectedTab, wire: WireTab): List<Leaf> {
        val group = expected.group
        val single = expected.descriptor
        return when {
            single != null -> {
                // A group with one inner tab is shown as one tab; the server may send it flat or as a group of one.
                val inner = wire.group?.singleOrNull()
                if (inner != null) listOf(Leaf(inner.id, single, inner)) else listOf(Leaf(wire.id, single, wire))
            }
            group != null -> {
                val wireInner = wire.group.orEmpty()
                assertEquals(group.innerTabs.size, wireInner.size, "inner tabs of ${wire.id}")
                group.innerTabs.mapIndexed { i, descriptor ->
                    assertEquals("${wire.id}/${descriptor.name}", wireInner[i].id, "inner tab id")
                    Leaf(wireInner[i].id, descriptor, wireInner[i])
                }
            }
            else -> error("tab ${expected.id} has neither a table nor a group")
        }
    }

    private fun checkFixture(label: String) {
        val fixture = ParityFixtures.create(dir, label)
        val local = InProcessDocument(fixture.path)
        ParityFixtures.assertKind(label, local.provider)
        val expected = expectedTabs(local.provider, local.fileName)
        val expectedLeaves = expected.flatMap { tab -> tab.descriptor?.let { listOf(it) } ?: tab.group?.innerTabs.orEmpty() }
        // Sanity before the server part: the in-process rows compute, and the fixture has rows to compare.
        val localRows = expectedLeaves.sumOf { it.rowCount }
        if (label != "unknown") assertTrue(localRows > 0, "$label: the in-process tabs have no rows")

        startServer().use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            val resolved = ParityWire.resolveTabs(client, docId)
            assertEquals(expected.map { it.id }, resolved.map { it.id }, "$label: tab ids")

            var comparedRows = 0
            for ((tab, wire) in expected.zip(resolved)) {
                for (leaf in leavesOf(tab, wire)) {
                    val where = "$label tab '${leaf.tabId}'"
                    assertEquals(leaf.descriptor.rowCount, leaf.info.rowCount, "$where: rowCount in the tab info")
                    assertEquals(leaf.descriptor.columns.map { it.name }, leaf.info.columnNames, "$where: column names")
                    assertEquals(
                        leaf.descriptor.predefinedFilters.take(MAX_FILTERS).map { it.label },
                        leaf.info.filterLabels,
                        "$where: filter labels",
                    )
                    val rows = ParityWire.fetchRows(client, docId, leaf.tabId, leaf.descriptor.rowCount)
                    assertEquals(leaf.descriptor.rowCount, rows.size, "$where: rows fetched")
                    rows.forEachIndexed { index, row -> wireAssertRow(leaf.descriptor, index, row, where) }
                    comparedRows += rows.size
                }
            }
            assertEquals(localRows, comparedRows, "$label: every row was compared")
        }
    }

    @Test
    fun `core Wasm rows equal the in-process rows`() = checkFixture("core Wasm")

    @Test
    fun `component rows equal the in-process rows`() = checkFixture("component")

    @Test
    fun `ELF rows equal the in-process rows`() = checkFixture("ELF")

    @Test
    fun `Mach-O rows equal the in-process rows`() = checkFixture("Mach-O")

    @Test
    fun `PE rows equal the in-process rows`() = checkFixture("PE")

    @Test
    fun `ZIP rows equal the in-process rows`() = checkFixture("ZIP")

    @Test
    fun `an unknown file's rows equal the in-process rows`() = checkFixture("unknown")

    @Test
    fun `a page that runs past the last row is clipped`() {
        val fixture = ParityFixtures.create(dir, "ELF")
        startServer().use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            val table = ParityWire.resolveTabs(client, docId).first { it.group == null && it.rowCount > 3 }
            val reply = client.docRequest("hexana/tableRows", docId) {
                put("tabId", table.id)
                put("from", table.rowCount - 2)
                put("count", 50)
            }.okObject()
            assertEquals(2, reply.wireObjects("rows").size)
            assertEquals(table.rowCount, reply.wireInt("rowCount"))
        }
    }

    private companion object {
        const val MAX_FILTERS = 31
    }
}
