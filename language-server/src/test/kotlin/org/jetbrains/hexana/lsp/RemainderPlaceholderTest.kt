package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import org.jetbrains.hexana.shared.TableTabsProviderRegistry
import org.jetbrains.hexana.shared.WasmTableTabsProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The hidden `remainder` placeholder `"<i>:+"`: one per registry provider with a non-null name probe. It resolves to the
 * `tableTabs` / `groupedTabs` entries whose names the probe did not advertise, so the server never loses a tab that a
 * probe leaves out (today: `Exceptions` of a Wasm module without tags whose code walk finds an exception surface).
 *
 * A remainder tab sorts where the in-process order puts it: `indexInProvider` is the probe index of the nearest
 * advertised name before it in `tableTabs` (`-1` when there is none), and `subIndex` counts from 1 after that anchor.
 */
class RemainderPlaceholderTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-remainder")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private val wasmProviderIndex: Int =
        TableTabsProviderRegistry.providers.indexOfFirst { it is WasmTableTabsProvider }.also { check(it >= 0) }

    /** `subIndex` of a `TabInfo`; absent on the wire means 0. */
    private fun subIndexOf(tab: JsonObject): Int = (tab["subIndex"] as? JsonPrimitive)?.content?.toInt() ?: 0

    private fun remainderTabs(client: LspTestClient, docId: String, providerIndex: Int = 0): List<JsonObject> =
        client.docRequest("hexana/tab", docId, 60_000) { put("placeholderId", "$providerIndex:+") }.okObject().wireObjects("tabs")

    // ---- the placeholder list ---------------------------------------------------------------------------------

    @Test
    fun `tabs lists one remainder per provider with a probe and none for a provider without one`() {
        val probed = ScriptedTabs(probe = listOf("A"), tables = listOf("A"))
        val unprobed = ScriptedTabs(probe = null, tables = listOf("X"))
        val file = Files.write(dir.resolve("blob.bin"), ByteArray(64) { it.toByte() })
        startServer(testConfig(tabProviders = listOf(probed, unprobed))).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val placeholders = ParityWire.placeholders(client, docId)
            val ids = placeholders.map { it.wireStr("id") }

            assertEquals(1, ids.count { it == "0:+" }, "one remainder for the probed provider in $ids")
            assertTrue("1:+" !in ids, "no remainder for a provider without a probe: $ids")
            assertTrue("1:*" in ids, "the provider without a probe keeps its provider placeholder: $ids")

            val remainder = placeholders.single { it.wireStr("id") == "0:+" }
            assertEquals("remainder", remainder.wireStr("kind"))
            assertEquals("High", remainder.wireStr("priority"))
            assertEquals(-1, remainder.wireInt("indexInProvider"))
        }
    }

    @Test
    fun `hello wasm lists a remainder for every probing provider, and each resolves to nothing`() {
        val fixture = ParityFixtures.create(dir, "core Wasm")
        val local = InProcessDocument(fixture.path)
        val context = TableTabsContext(fileName = local.fileName)
        val probing = TableTabsProviderRegistry.providers.withIndex()
            .filter { (_, tabs) -> tabs.availableTabNames(local.provider, context) != null }
            .map { it.index }
        assertTrue(wasmProviderIndex in probing, "the Wasm provider probes hello.wasm")

        startServer().use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            val ids = ParityWire.placeholders(client, docId).map { it.wireStr("id") }
            val remainders = ids.filter { it.endsWith(":+") }.sortedBy { it.substringBefore(':').toInt() }
            assertEquals(probing.map { "$it:+" }, remainders)
            for (index in probing) {
                val titles = remainderTabs(client, docId, index).map { it.wireStr("title") }
                assertEquals(emptyList(), titles, "remainder $index:+ of hello.wasm")
            }
        }
    }

    // ---- a tagless module with an exception surface ------------------------------------------------------------

    @Test
    fun `a tagless module gets Exceptions through the remainder, between Functions and Custom`() {
        val fixture = ParityFixtures.create(dir, "tagless Wasm")
        val local = InProcessDocument(fixture.path)
        val context = TableTabsContext(fileName = local.fileName)
        val wasmTabs = TableTabsProviderRegistry.providers[wasmProviderIndex]
        val inProcess = wasmTabs.tableTabs(local.provider, context)
        val inProcessNames = inProcess.map { it.name }
        val probe = assertNotNull(wasmTabs.availableTabNames(local.provider, context)).first
        assertTrue("Exceptions" in inProcessNames, "precondition: in-process tableTabs has Exceptions, got $inProcessNames")
        assertTrue("Exceptions" !in probe, "precondition: the tag-based probe does not advertise Exceptions, got $probe")
        val functions = probe.indexOf("Functions")
        assertTrue(functions >= 0, "precondition: the probe lists Functions, got $probe")

        startServer().use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            val ids = ParityWire.placeholders(client, docId).map { it.wireStr("id") }
            assertTrue("$wasmProviderIndex:Exceptions" !in ids, "Exceptions has no named placeholder: $ids")
            assertTrue("$wasmProviderIndex:+" in ids, "the Wasm provider has a remainder placeholder: $ids")

            val tabs = remainderTabs(client, docId, wasmProviderIndex)
            assertEquals(listOf("Exceptions"), tabs.map { it.wireStr("title") }, "the remainder holds Exceptions only")
            val exceptions = tabs.single()
            assertEquals("$wasmProviderIndex:Exceptions", exceptions.wireStr("id"))
            assertEquals("High", exceptions.wireStr("priority"))
            assertEquals(wasmProviderIndex, exceptions.wireInt("providerIndex"))
            assertEquals(functions, exceptions.wireInt("indexInProvider"), "anchored at the probe index of Functions")
            assertEquals(1, subIndexOf(exceptions), "first remainder name after its anchor")

            // Same rows as in process.
            val descriptor = inProcess.single { it.name == "Exceptions" }
            assertEquals(descriptor.rowCount, exceptions.wireInt("rowCount"))
            val rows = ParityWire.fetchRows(client, docId, "$wasmProviderIndex:Exceptions", descriptor.rowCount)
            rows.forEachIndexed { i, row -> wireAssertRow(descriptor, i, row, "tagless Exceptions") }

            // Merged with the named tabs, the Wasm provider's strip equals the in-process tableTabs order.
            val strip = ParityWire.resolveTabs(client, docId) { it.wireInt("providerIndex") == wasmProviderIndex }
                .filter { it.providerIndex == wasmProviderIndex }
                .map { it.title }
            val expected = expectedTabs(local.provider, local.fileName)
                .filter { it.providerIndex == wasmProviderIndex }
                .map { it.title }
            assertEquals(expected, strip, "Wasm tabs in strip order")
            val at = strip.indexOf("Exceptions")
            val before = strip.subList(0, at)
            assertTrue("Functions" in before, "Exceptions comes after Functions: $strip")
            if ("Custom" in strip) assertTrue(strip.indexOf("Custom") > at, "Exceptions comes before Custom: $strip")
        }
    }

    // ---- the order keys, on a synthetic provider ----------------------------------------------------------------

    @Test
    fun `remainder tabs take the anchor of the nearest advertised name before them and count subIndex from 1`() {
        val tabs = ScriptedTabs(probe = listOf("A", "C"), tables = listOf("A", "B1", "B2", "C", "D"))
        val file = Files.write(dir.resolve("blob.bin"), ByteArray(64) { it.toByte() })
        startServer(testConfig(tabProviders = listOf(tabs))).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val keys = remainderTabs(client, docId).associate { it.wireStr("title") to (it.wireInt("indexInProvider") to subIndexOf(it)) }

            assertEquals(mapOf("B1" to (0 to 1), "B2" to (0 to 2), "D" to (1 to 1)), keys)
            assertEquals(listOf("A", "B1", "B2", "C", "D"), ParityWire.resolveTabs(client, docId).map { it.title })
        }
    }

    @Test
    fun `a remainder tab before every advertised name is anchored at -1`() {
        val tabs = ScriptedTabs(probe = listOf("Y"), tables = listOf("X", "Y"))
        val file = Files.write(dir.resolve("blob.bin"), ByteArray(64) { it.toByte() })
        startServer(testConfig(tabProviders = listOf(tabs))).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val x = remainderTabs(client, docId).single()
            assertEquals("X", x.wireStr("title"))
            assertEquals(-1, x.wireInt("indexInProvider"))
            assertEquals(1, subIndexOf(x))
            assertEquals(listOf("X", "Y"), ParityWire.resolveTabs(client, docId).map { it.title })
        }
    }

    @Test
    fun `grouped remainder tabs land where the in-process order puts them`() {
        // Ordinary probe A, C of A, B, C, D; grouped probe G1 of G0, G1, G2. In process: ordinary tabs, then groups.
        val tabs = ScriptedTabs(
            probe = listOf("A", "C"),
            tables = listOf("A", "B", "C", "D"),
            groupProbe = listOf("G1"),
            groups = listOf("G0", "G1", "G2"),
        )
        val file = Files.write(dir.resolve("blob.bin"), ByteArray(64) { it.toByte() })
        startServer(testConfig(tabProviders = listOf(tabs))).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val titles = remainderTabs(client, docId).map { it.wireStr("title") }
            assertEquals(listOf("B", "D", "G0", "G2"), titles, "in tableTabs then groupedTabs order")

            val strip = ParityWire.resolveTabs(client, docId).map { it.title }
            assertEquals(listOf("A", "B", "C", "D", "G0", "G1", "G2"), strip)
        }
    }

    @Test
    fun `a throwing tableTabs fails the remainder with tabFailed and leaves the named tabs alone`() {
        val tabs = ScriptedTabs(probe = listOf("A", "C"), tables = listOf("A", "B", "C"), tableTabsThrows = true)
        val file = Files.write(dir.resolve("blob.bin"), ByteArray(64) { it.toByte() })
        startServer(testConfig(tabProviders = listOf(tabs))).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            ParityWire.assertFailed(client.docRequest("hexana/tab", docId) { put("placeholderId", "0:+") }, "tabFailed")

            for (name in listOf("A", "C")) {
                val named = client.docRequest("hexana/tab", docId) { put("placeholderId", "0:$name") }.okObject()
                assertEquals(listOf(name), named.wireObjects("tabs").map { it.wireStr("title") })
                client.docRequest("hexana/tableRows", docId) {
                    put("tabId", "0:$name")
                    put("from", 0)
                    put("count", 10)
                }.ok()
            }
        }
    }

    /**
     * A provider with a scripted probe. `singleTab` builds a named tab on its own, so a throwing `tableTabs` reaches
     * only the remainder (and the provider placeholder, when [probe] is `null`).
     */
    private class ScriptedTabs(
        private val probe: List<String>?,
        private val tables: List<String>,
        private val groupProbe: List<String> = emptyList(),
        private val groups: List<String> = emptyList(),
        private val tableTabsThrows: Boolean = false,
    ) : TableTabsProvider {
        override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> {
            if (tableTabsThrows) error("scripted tableTabs failure")
            return tables.map(::table)
        }

        override fun groupedTabs(provider: BinaryProvider): List<GroupedTableTabDescriptor> =
            groups.map { GroupedTableTabDescriptor(it, listOf(table("$it one"), table("$it two"))) }

        override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>>? =
            probe?.let { it to groupProbe }

        override fun tabPriority(name: String, provider: BinaryProvider): TabPriority = TabPriority.High

        override fun singleTab(name: String, provider: BinaryProvider, context: TableTabsContext): TableTabDescriptor? =
            if (name in tables) table(name) else null

        private fun table(name: String) = TableTabDescriptor(
            name = name,
            columns = listOf(ColumnDescriptor("Value") { CellValue(it) }),
            rowCount = 2,
        )
    }
}
