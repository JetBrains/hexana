package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `hexana/tabs` followed by `hexana/tab` per placeholder (provider and remainder placeholders expanded)
 * resolves to the tabs, in the order, that the in-process providers give: per registry provider `tableTabs`
 * then `groupedTabs`, sorted by priority, provider index and index in the provider, Low priority last.
 */
class TabResolutionParityTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-tabs")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun checkFixture(label: String) {
        val fixture = ParityFixtures.create(dir, label)
        val local = InProcessDocument(fixture.path)
        ParityFixtures.assertKind(label, local.provider)
        val expected = expectedTabs(local.provider, local.fileName)
        if (label != "unknown") assertTrue(expected.isNotEmpty(), "$label: the in-process providers gave no tab")
        // hello.wasm imports a tag and has no tag section: the probe must advertise Tags (and Exceptions), or the
        // per-placeholder resolution loses them. Exceptions may be absent only when it is absent in process too,
        // which the strict comparison below already covers.
        if (label == "core Wasm") {
            assertTrue(expected.any { it.title == "Tags" }, "core Wasm fixture: in-process Tags tab expected")
        }
        // The tagless module's Exceptions tab comes only through the remainder placeholder, never a named one.
        if (label == "tagless Wasm") {
            assertTrue(expected.any { it.title == "Exceptions" }, "tagless Wasm fixture: in-process Exceptions tab expected")
        }

        startServer().use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            if (label == "tagless Wasm") {
                val named = ParityWire.placeholders(client, docId).filter { it.wireStr("id").endsWith(":Exceptions") }
                assertEquals(emptyList(), named.map { it.wireStr("id") }, "no named Exceptions placeholder for a tagless module")
            }
            val resolved = ParityWire.resolveTabs(client, docId)

            assertEquals(expected.map { it.id }, resolved.map { it.id }, "$label: tab ids in order")
            assertEquals(expected.map { it.title }, resolved.map { it.title }, "$label: tab titles in order")
            assertEquals(expected.map { it.priority }, resolved.map { it.priority }, "$label: priorities")
            assertEquals(expected.map { it.providerIndex }, resolved.map { it.providerIndex }, "$label: provider indexes")

            // A group with several inner tabs carries them, with ids "<group id>/<inner name>".
            for ((tab, wire) in expected.zip(resolved)) {
                val inner = tab.group?.innerTabs ?: continue
                if (inner.size < 2) continue
                val wireInner = assertNotNull(wire.group, "$label: group ${tab.id} sent no inner tabs")
                assertEquals(inner.map { "${tab.id}/${it.name}" }, wireInner.map { it.id }, "$label: inner ids of ${tab.id}")
                assertEquals(inner.map { it.name }, wireInner.map { it.title }, "$label: inner titles of ${tab.id}")
            }
        }
    }

    @Test
    fun `core Wasm resolves to the in-process tabs`() = checkFixture("core Wasm")

    @Test
    fun `a tagless Wasm module with an exception surface resolves to the in-process tabs`() = checkFixture("tagless Wasm")

    @Test
    fun `component resolves to the in-process tabs`() = checkFixture("component")

    @Test
    fun `ELF resolves to the in-process tabs`() = checkFixture("ELF")

    @Test
    fun `Mach-O resolves to the in-process tabs`() = checkFixture("Mach-O")

    @Test
    fun `PE resolves to the in-process tabs`() = checkFixture("PE")

    @Test
    fun `ZIP resolves to the in-process tabs`() = checkFixture("ZIP")

    @Test
    fun `an unknown file resolves to the in-process tabs`() = checkFixture("unknown")

    /** Advertises [names] without a table behind them: every `singleTab` is `null`. */
    private class GhostTabs(private val names: List<String>?) : TableTabsProvider {
        override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> = emptyList()

        override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>>? =
            names?.let { it to emptyList() }

        override fun singleTab(name: String, provider: BinaryProvider, context: TableTabsContext): TableTabDescriptor? = null
    }

    /** One real tab, so the document has something to list beside the ghosts. */
    private class OneRealTab : TableTabsProvider {
        override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> = listOf(
            TableTabDescriptor("Real", listOf(ColumnDescriptor("A") { CellValue(it) }), rowCount = 3),
        )

        override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>>? =
            listOf("Real") to emptyList()
    }

    @Test
    fun `a placeholder that singleTab resolves to null yields no tabs`() {
        val fixture = ParityFixtures.create(dir, "core Wasm")
        val config = testConfig(tabProviders = listOf(GhostTabs(listOf("Ghost")), OneRealTab(), GhostTabs(names = null)))
        startServer(config).use { client ->
            val docId = client.open(fixture.path.toString()).wireStr("docId")
            val placeholders = ParityWire.placeholders(client, docId)
            val byId = placeholders.associateBy { it.wireStr("id") }

            val ghost = assertNotNull(byId["0:Ghost"], "placeholder 0:Ghost in ${byId.keys}")
            assertEquals("table", ghost.wireStr("kind"))
            val ghostReply = client.docRequest("hexana/tab", docId) { put("placeholderId", "0:Ghost") }.okObject()
            assertEquals(emptyList(), ghostReply.wireObjects("tabs"), "a null singleTab gives {tabs: []}")

            // A provider without a cheap probe gets one provider placeholder; no table behind it either.
            val providerPlaceholder = assertNotNull(byId["2:*"], "placeholder 2:* in ${byId.keys}")
            assertEquals("provider", providerPlaceholder.wireStr("kind"))
            val providerReply = client.docRequest("hexana/tab", docId) { put("placeholderId", "2:*") }.okObject()
            assertEquals(emptyList(), providerReply.wireObjects("tabs"))

            // The real tab is unaffected.
            val real = ParityWire.resolveTabs(client, docId)
            assertEquals(listOf("1:Real"), real.map { it.id })
            assertEquals(3, real.single().rowCount)
        }
    }
}
