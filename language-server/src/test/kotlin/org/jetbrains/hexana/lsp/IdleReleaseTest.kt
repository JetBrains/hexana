package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jetbrains.hexana.lsp.LspTestSupport.awaitCondition
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.readRangeBytes
import org.jetbrains.hexana.lsp.LspTestSupport.string
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import org.jetbrains.hexana.lsp.LspTestSupport.tableRows
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IdleReleaseTest {
    private val quiet = IdleReleasePolicy(enabled = true, quietMillis = 200)

    @Test
    fun `the mapping is released when quiet, the file can be replaced, and a new open sees the new content`() {
        LspTempDir().use { dir ->
            val file = dir.patternFile()
            startServer(testConfig(idleRelease = quiet)).use { client ->
                val docId = client.openDoc(file)
                client.readRange(docId, 0, 16).ok()
                assertEquals(1, client.server.openMappingCount())

                awaitCondition("the idle release", timeoutMs = 3_000) { client.server.openMappingCount() == 0 }

                val replacement = dir.path.resolve("replacement.bin")
                Files.write(replacement, ByteArray(8192) { 0x7E })
                Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)

                val fresh = client.openDoc(file)
                assertContentEquals(ByteArray(16) { 0x7E }, readRangeBytes(client.readRange(fresh, 0, 16)))
            }
        }
    }

    @Test
    fun `an unchanged file remaps on the next readRange without parsing again`() {
        LspTempDir().use { dir ->
            val factory = CountingProviderFactory()
            val providers = listOf(InjectedTabsProvider(listOf("A")))
            val config = testConfig(tabProviders = providers, providerFactory = factory, idleRelease = quiet)
            startServer(config).use { client ->
                val docId = client.openDoc(dir.minimalWasm())
                client.docRequest("hexana/structure", docId)
                assertEquals(1, factory.count.get())

                awaitCondition("the idle release", timeoutMs = 3_000) { client.server.openMappingCount() == 0 }

                val read = client.readRange(docId, 0, 4)
                assertContentEquals(byteArrayOf(0, 0x61, 0x73, 0x6d), readRangeBytes(read))
                assertEquals(1, client.server.openMappingCount(), "the read remaps the file")
                assertEquals(1, factory.count.get(), "a byte request must not rebuild the provider")
            }
        }
    }

    @Test
    fun `a file changed while released gives documentChanged and fileChanged`() {
        LspTempDir().use { dir ->
            val file = dir.patternFile()
            startServer(testConfig(idleRelease = quiet)).use { client ->
                val docId = client.openDoc(file)
                awaitCondition("the idle release", timeoutMs = 3_000) { client.server.openMappingCount() == 0 }

                val replacement = dir.path.resolve("replacement.bin")
                Files.write(replacement, ByteArray(8192) { 0x7E })
                Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)

                val reply = client.readRange(docId, 0, 16)
                assertEquals("fileChanged", reply.err().kind)
                val notification = client.awaitNotification("hexana/documentChanged")
                val params = notification["params"]!!.jsonObject
                assertEquals(docId, params.string("docId"))
                assertEquals("modified", params.string("reason"))
            }
        }
    }

    @Test
    fun `tableRows after a release returns the rows it returned before`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("A"), rowCount = 7)
            startServer(testConfig(tabProviders = listOf(provider), idleRelease = quiet)).use { client ->
                val docId = client.openDoc(dir.patternFile())
                client.tab(docId, "0:A").ok()
                val before = client.tableRows(docId, "0:A", from = 0, count = 7).okObject()
                assertEquals(7, before["rows"]!!.jsonArray.size)

                awaitCondition("the idle release", timeoutMs = 3_000) { client.server.openMappingCount() == 0 }

                val after = client.tableRows(docId, "0:A", from = 0, count = 7).okObject()
                assertEquals(before, after)
            }
        }
    }

    @Test
    fun `a slow tab in flight longer than the quiet period keeps the mapping until it finishes`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Slow"))
            provider.delays["Slow"] = 1_200
            startServer(testConfig(tabProviders = listOf(provider), idleRelease = quiet)).use { client ->
                val docId = client.openDoc(dir.patternFile())
                assertEquals(1, client.server.openMappingCount())

                val slow = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") }).second
                awaitCondition("the slow tab to start") { provider.singleTabCalls("Slow") == 1 }
                val started = System.nanoTime()
                // Poll across several quiet periods: the request is in flight, so nothing may be released.
                while ((System.nanoTime() - started) / 1_000_000 < 800) {
                    assertTrue(!slow.isDone, "the slow tab finished early")
                    assertEquals(1, client.server.openMappingCount(), "released while a request was in flight")
                    Thread.sleep(50)
                }

                slow.get(10, TimeUnit.SECONDS).ok()
                awaitCondition("the release after the tab finished", timeoutMs = 3_000) { client.server.openMappingCount() == 0 }
            }
        }
    }
}
