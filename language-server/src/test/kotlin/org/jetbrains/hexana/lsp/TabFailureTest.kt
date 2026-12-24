package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import org.jetbrains.hexana.lsp.LspTestSupport.tableRows
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TabFailureTest {
    private fun RpcError.message(): String = (data as JsonObject)["message"]!!.jsonPrimitive.content

    @Test
    fun `a throwing tab answers tabFailed with the exception message, and a retry after the fault is cleared works`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("A", "B", "C"))
            provider.failures["B"] = "boom in B"
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())

                val failed = client.tab(docId, "0:B").err()
                assertEquals(-32803, failed.code)
                assertEquals("tabFailed", failed.kind)
                assertTrue(failed.message().contains("boom in B"), "message was: ${failed.message()}")

                // Other tabs are unaffected.
                assertEquals(1, client.tab(docId, "0:A").okObject()["tabs"]!!.jsonArray.size)
                assertEquals(1, client.tab(docId, "0:C").okObject()["tabs"]!!.jsonArray.size)

                // The failure is not memoized: still failing while the fault is there, then it recovers.
                assertEquals("tabFailed", client.tab(docId, "0:B").err().kind)
                provider.failures.remove("B")
                val retried = client.tab(docId, "0:B").okObject()["tabs"]!!.jsonArray
                assertEquals(1, retried.size)
                assertEquals("0:B", retried[0].jsonObject["id"]!!.jsonPrimitive.content)
                assertEquals(3, provider.singleTabCalls("B"))
                assertEquals(5, client.tableRows(docId, "0:B").okObject()["rowCount"]!!.jsonPrimitive.int)
            }
        }
    }

    @Test
    fun `the failTab hook fails the named tab only`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Segments", "Symbols"))
            val config = testConfig(tabProviders = listOf(provider), testHooks = TestHooks(failTab = setOf("Segments")))
            startServer(config).use { client ->
                val docId = client.openDoc(dir.patternFile())

                val failed = client.tab(docId, "0:Segments").err()
                assertEquals(-32803, failed.code)
                assertEquals("tabFailed", failed.kind)
                assertEquals("test hook", failed.message())
                // The hook stays on, so a retry fails again.
                assertEquals("tabFailed", client.tab(docId, "0:Segments").err().kind)

                assertEquals(1, client.tab(docId, "0:Symbols").okObject()["tabs"]!!.jsonArray.size)
            }
        }
    }

    // A rows computation that throws is a failed descriptor computation, and the error kinds list
    // tabFailed for exactly that ("the descriptor computation threw"). There is no separate rows kind.
    @Test
    fun `the failTableRows hook fails tableRows of the named tab with tabFailed`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Segments", "Symbols"))
            val config = testConfig(tabProviders = listOf(provider), testHooks = TestHooks(failTableRows = setOf("Symbols")))
            startServer(config).use { client ->
                val docId = client.openDoc(dir.patternFile())

                // The tab itself resolves; only its rows fail.
                assertEquals(1, client.tab(docId, "0:Symbols").okObject()["tabs"]!!.jsonArray.size)
                val failed = client.tableRows(docId, "0:Symbols").err()
                assertEquals(-32803, failed.code)
                assertEquals("tabFailed", failed.kind)
                assertTrue(failed.message().isNotBlank())

                assertEquals(5, client.tableRows(docId, "0:Segments").okObject()["rowCount"]!!.jsonPrimitive.int)
            }
        }
    }

    // ---- hooks on provider placeholders --------------------------------------------------------------------

    /** A provider without a cheap probe: one `provider` placeholder that expands to [names]. */
    private class WholeTabs(private val names: List<String>) : TableTabsProvider {
        override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> = names.map { name ->
            TableTabDescriptor(name, listOf(ColumnDescriptor("Value") { CellValue(it) }), rowCount = 3)
        }

        override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>>? = null
    }

    /** Provider 0 has the named placeholder `0:A`; provider 1 is the provider placeholder `1:*` with tabs X and Y. */
    private fun mixedProviders() = listOf(InjectedTabsProvider(listOf("A")), WholeTabs(listOf("X", "Y")))

    private fun RpcReply.tabTitles(): List<String> = okObject()["tabs"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }

    @Test
    fun `failProviderTabs fails every provider placeholder and no named one`() {
        LspTempDir().use { dir ->
            val config = testConfig(tabProviders = mixedProviders(), testHooks = TestHooks(failProviderTabs = true))
            startServer(config).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val failed = client.tab(docId, "1:*").err()
                assertEquals(-32803, failed.code)
                assertEquals("tabFailed", failed.kind)
                assertEquals("test hook", failed.message())
                assertEquals(listOf("A"), client.tab(docId, "0:A").tabTitles())
            }
        }
    }

    @Test
    fun `failTab and delayTab do not match a provider placeholder`() {
        LspTempDir().use { dir ->
            // "*" is the name part of a provider placeholder id; X is a tab the provider placeholder yields.
            val hooks = TestHooks(failTab = setOf("*", "X"), delayTabMs = mapOf("*" to 5_000L, "Y" to 5_000L))
            startServer(testConfig(tabProviders = mixedProviders(), testHooks = hooks)).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val (reply, ms) = LspTestSupport.timed { client.tab(docId, "1:*") }
                assertEquals(listOf("X", "Y"), reply.tabTitles())
                assertTrue(ms < 2_000, "a provider placeholder is not delayed by delayTab, took $ms ms")
            }
        }
    }

    @Test
    fun `delayProviderTabs delays only provider placeholders`() {
        LspTempDir().use { dir ->
            val config = testConfig(tabProviders = mixedProviders(), testHooks = TestHooks(delayProviderTabsMs = 1_500))
            startServer(config).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val (named, namedMs) = LspTestSupport.timed { client.tab(docId, "0:A") }
                assertEquals(listOf("A"), named.tabTitles())
                assertTrue(namedMs < 1_000, "a named placeholder is not delayed, took $namedMs ms")

                val (whole, wholeMs) = LspTestSupport.timed { client.tab(docId, "1:*") }
                assertEquals(listOf("X", "Y"), whole.tabTitles())
                assertTrue(wholeMs >= 1_400, "the provider placeholder waited for the hook, took $wholeMs ms")
            }
        }
    }

    @Test
    fun `failProviderTabs on a native ELF fails its provider placeholder and the hex still reads`() {
        val dir = Files.createTempDirectory("hexana-lsp-tabfail")
        try {
            val elf = ParityFixtures.create(dir, "ELF").path
            startServer(testConfig(testHooks = TestHooks(failProviderTabs = true))).use { client ->
                val docId = client.openDoc(elf)
                val placeholders = ParityWire.placeholders(client, docId)
                val providerIds = placeholders.filter { it.wireStr("kind") == "provider" }.map { it.wireStr("id") }
                assertTrue(providerIds.isNotEmpty(), "an ELF lists a provider placeholder")
                for (id in providerIds) {
                    val failed = client.tab(docId, id).err()
                    assertEquals("tabFailed", failed.kind, "provider placeholder $id")
                    assertEquals("test hook", failed.message())
                }
                // Named placeholders of other providers are not touched.
                for (p in placeholders.filter { it.wireStr("kind") != "provider" }) {
                    assertTrue(client.tab(docId, p.wireStr("id")).error == null, "named placeholder ${p.wireStr("id")}")
                }
                assertEquals(16, LspTestSupport.readRangeBytes(client.readRange(docId, 0, 16)).size)
            }
        } finally {
            ParityFixtures.deleteQuietly(dir)
        }
    }

    @Test
    fun `failTableRows matches the resolved title of a native tab`() {
        val dir = Files.createTempDirectory("hexana-lsp-rowsfail")
        try {
            val elf = ParityFixtures.create(dir, "ELF").path
            startServer(testConfig(testHooks = TestHooks(failTableRows = setOf("Symbols")))).use { client ->
                val docId = client.openDoc(elf)
                val tabs = ParityWire.resolveTabs(client, docId) { it.wireStr("kind") == "provider" }
                val symbols = tabs.singleOrNull { it.title == "Symbols" } ?: error("no Symbols tab in ${tabs.map { it.title }}")
                val sections = tabs.single { it.title == "Sections" }

                val failed = client.tableRows(docId, symbols.id).err()
                assertEquals(-32803, failed.code)
                assertEquals("tabFailed", failed.kind)
                assertEquals(sections.rowCount, client.tableRows(docId, sections.id).okObject()["rowCount"]!!.jsonPrimitive.int)
            }
        } finally {
            ParityFixtures.deleteQuietly(dir)
        }
    }
}
