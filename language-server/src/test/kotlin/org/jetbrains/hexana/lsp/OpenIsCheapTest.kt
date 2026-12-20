package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.placeholderIds
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.readRangeBytes
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import org.jetbrains.hexana.lsp.LspTestSupport.tableRows
import org.jetbrains.hexana.lsp.LspTestSupport.timed
import org.jetbrains.hexana.shared.fileTypeDescription
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenIsCheapTest {
    @Test
    fun `open and readRange answer within 1 s while every tab takes 5 s`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("A", "B", "C"))
            listOf("A", "B", "C").forEach { provider.delays[it] = 5_000 }
            val file = dir.patternFile()
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val (docId, openMillis) = timed { client.openDoc(file) }
                assertTrue(openMillis < 1_000, "open took $openMillis ms")

                val (read, readMillis) = timed { client.readRange(docId, 0, 32) }
                assertTrue(readMillis < 1_000, "readRange took $readMillis ms")
                assertContentEquals(LspTestSupport.patternBytes(32), readRangeBytes(read))
                assertEquals(0, provider.singleTabCalls("A") + provider.singleTabCalls("B") + provider.singleTabCalls("C"))
            }
        }
    }

    @Test
    fun `open does not build the provider, the first structure builds it once`() {
        LspTempDir().use { dir ->
            val factory = CountingProviderFactory()
            val provider = InjectedTabsProvider(listOf("A"))
            val config = testConfig(tabProviders = listOf(provider), providerFactory = factory)
            startServer(config).use { client ->
                val docId = client.openDoc(dir.minimalWasm())
                client.readRange(docId, 0, 8).ok()
                assertEquals(0, factory.count.get(), "hexana/open and hexana/readRange must not parse")

                client.docRequest("hexana/structure", docId)
                assertEquals(1, factory.count.get())

                client.placeholderIds(docId)
                client.tab(docId, "0:A").ok()
                client.tableRows(docId, "0:A").ok()
                client.docRequest("hexana/structure", docId)
                client.readRange(docId, 0, 8).ok()
                assertEquals(1, factory.count.get(), "later requests reuse the provider")
            }
        }
    }

    /**
     * The format label of a ZIP or DEX file must not cost a second provider. Either open derives the label without a
     * provider (factory count 0 after open), or it builds the provider through `providerFactory` and keeps it as the
     * generation's provider (count 1 after open). In both cases a whole session builds exactly one provider.
     */
    private fun checkOneProviderPerSession(label: String, file: Path) {
        val expectedLabel = InProcessDocument(file).let { fileTypeDescription(it.provider, it.fileName) }
        val factory = CountingProviderFactory()
        startServer(testConfig(providerFactory = factory)).use { client ->
            val (opened, openMillis) = timed { client.open(file.toString()) }
            assertTrue(openMillis < 1_000, "$label: open took $openMillis ms")
            assertEquals(expectedLabel, opened.wireObjectOrNull("format")?.wireStr("label"), "$label: format label")
            assertTrue(factory.count.get() <= 1, "$label: open built ${factory.count.get()} providers")

            val docId = opened.wireStr("docId")
            client.docRequest("hexana/structure", docId, 30_000).ok()
            for (id in client.placeholderIds(docId)) client.tab(docId, id, 30_000)
            client.docRequest("hexana/structure", docId, 30_000).ok()
            assertEquals(1, factory.count.get(), "$label: one provider per session, the one open may have built included")
        }
    }

    @Test
    fun `a ZIP file builds one provider per session, open included`() {
        LspTempDir().use { dir -> checkOneProviderPerSession("ZIP", ParityFixtures.create(dir.path, "ZIP").path) }
    }

    @Test
    fun `a DEX file builds one provider per session, open included`() {
        LspTempDir().use { dir ->
            // A header-only DEX: magic "dex\n035\0", header_size 0x70, little-endian tag, every table empty.
            val header = ByteBuffer.allocate(0x70).order(ByteOrder.LITTLE_ENDIAN)
            header.put("dex\n035\u0000".encodeToByteArray())
            header.putInt(0x20, 0x70)
            header.putInt(0x24, 0x70)
            header.putInt(0x28, 0x12345678)
            val file = Files.write(dir.path.resolve("classes.dex"), header.array())
            checkOneProviderPerSession("DEX", file)
        }
    }

    @Test
    fun `the first tabs request builds the provider once, even racing a structure request`() {
        LspTempDir().use { dir ->
            val factory = CountingProviderFactory()
            val provider = InjectedTabsProvider(listOf("A"))
            val config = testConfig(tabProviders = listOf(provider), providerFactory = factory)
            startServer(config).use { client ->
                val docId = client.openDoc(dir.minimalWasm())
                assertEquals(0, factory.count.get())

                val tabs = client.request("hexana/tabs", LspTestClient.docParams(docId))
                val structure = client.request("hexana/structure", LspTestClient.docParams(docId))
                tabs.second.get(10, TimeUnit.SECONDS).ok()
                structure.second.get(10, TimeUnit.SECONDS)
                assertEquals(1, factory.count.get(), "the per-session provider is built exactly once")

                client.tab(docId, "0:A").ok()
                assertEquals(1, factory.count.get())
            }
        }
    }
}
