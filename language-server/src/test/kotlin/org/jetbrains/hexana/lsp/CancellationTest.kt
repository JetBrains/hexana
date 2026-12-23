package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import org.jetbrains.hexana.lsp.LspTestSupport.timed
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CancellationTest {
    @Test
    fun `an open cancelled while it runs leaves no document behind`() {
        LspTempDir().use { dir ->
            val opening = CountDownLatch(1)
            val cancelled = CountDownLatch(1)
            val releases = AtomicInteger()
            // Holds the first open at its last step before the document is registered.
            val factory = ProviderFactory { kind, head, path, fileSize, source ->
                opening.countDown()
                check(cancelled.await(10, TimeUnit.SECONDS)) { "the open was never cancelled" }
                ProviderFactory.DEFAULT.create(kind, head, path, fileSize, source)
            }
            val config = testConfig(providerFactory = factory, onMappingReleased = { releases.incrementAndGet() })
            startServer(config).use { client ->
                val file = dir.patternFile()
                val (id, reply) = client.request("hexana/open", buildJsonObject { put("path", file.toString()) })
                assertTrue(opening.await(10, TimeUnit.SECONDS), "the open never started")
                client.cancel(id)
                // Messages are read in order and this one is answered by the reader, so its reply means the cancel took effect.
                assertEquals(-32601, client.call("hexana/noSuchMethod").err().code)
                cancelled.countDown()

                assertEquals(-32800, reply.get(10, TimeUnit.SECONDS).err().code)
                assertEquals(0, client.server.openMappingCount(), "the cancelled open must release its mapping")
                assertEquals(1, releases.get(), "the mapping is released once")
                assertEquals("documentNotFound", client.docRequest("hexana/close", "d1").err().kind, "the document must be forgotten")

                // The cancelled open got as far as taking the first id, and the server still opens documents.
                val docId = client.openDoc(file)
                assertEquals("d2", docId)
                client.readRange(docId, 0, 16).ok()
            }
        }
    }

    @Test
    fun `cancelling a search of a 3 GiB file answers -32800 within 2 s and the next request works`() {
        LspTempDir().use { dir ->
            val file = LargeSparseElf.write(dir.path.resolve("big.elf"))
            startServer().use { client ->
                val docId = client.openDoc(file)
                val pattern = Base64.getEncoder().encodeToString("ABSENT-PATTERN-0123456789".encodeToByteArray())
                val (id, reply) = client.request(
                    "hexana/search",
                    LspTestClient.docParams(docId) {
                        put("pattern", pattern)
                        put("from", 0L)
                        put("reverse", false)
                    },
                )
                Thread.sleep(100)
                assertFalse(reply.isDone, "the search of an absent pattern must still be running")

                val (answer, millis) = timed {
                    client.cancel(id)
                    reply.get(10, TimeUnit.SECONDS)
                }
                assertEquals(-32800, answer.err().code)
                assertTrue(millis < 2_000, "cancel took $millis ms")

                val read = client.readRange(docId, 0, 16)
                assertEquals(16, LspTestSupport.readRangeBytes(read).size)
            }
        }
    }

    @Test
    fun `a cancelled tab is not memoized`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Slow", "Other"))
            provider.delays["Slow"] = 500
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val (id, reply) = client.request(
                    "hexana/tab",
                    LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") },
                )
                LspTestSupport.awaitCondition("the tab computation to start") { provider.singleTabCalls("Slow") == 1 }
                client.cancel(id)
                assertEquals(-32800, reply.get(5, TimeUnit.SECONDS).err().code)

                // Not memoized: the same placeholder computes again instead of joining the cancelled run.
                val again = client.tab(docId, "0:Slow")
                assertEquals(1, again.okObject()["tabs"]!!.jsonArray.size)
                assertEquals(2, provider.singleTabCalls("Slow"))

                // A tab that finished is memoized: no third computation.
                client.tab(docId, "0:Slow").ok()
                assertEquals(2, provider.singleTabCalls("Slow"))
            }
        }
    }

    @Test
    fun `cancelling one of two waiters on a placeholder leaves the shared computation to the other`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Slow"))
            provider.delays["Slow"] = 1_000
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val (firstId, first) = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") })
                LspTestSupport.awaitCondition("the tab computation to start") { provider.singleTabCalls("Slow") == 1 }
                val (_, second) = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") })
                Thread.sleep(50)

                client.cancel(firstId)
                assertEquals(-32800, first.get(5, TimeUnit.SECONDS).err().code)

                val tabs = second.get(10, TimeUnit.SECONDS).okObject()["tabs"]!!.jsonArray
                assertEquals(1, tabs.size, "the waiter that was not cancelled gets the tab")
                assertEquals(1, provider.singleTabCalls("Slow"), "the shared computation ran once and was not restarted")
            }
        }
    }

    @Test
    fun `cancelling a tab request does not fail a tableRows request waiting on the same placeholder`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Slow"))
            provider.delays["Slow"] = 1_000
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val (tabId, tab) = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") })
                LspTestSupport.awaitCondition("the tab computation to start") { provider.singleTabCalls("Slow") == 1 }
                val (_, rows) = client.request(
                    "hexana/tableRows",
                    LspTestClient.docParams(docId) {
                        put("tabId", "0:Slow")
                        put("from", 0)
                        put("count", 10)
                    },
                )
                Thread.sleep(50)

                client.cancel(tabId)
                assertEquals(-32800, tab.get(5, TimeUnit.SECONDS).err().code)

                val reply = rows.get(10, TimeUnit.SECONDS)
                assertEquals(null, reply.error, "tableRows must not inherit the other request's cancellation")
                assertEquals(5, reply.okObject().wireInt("rowCount"))
                assertEquals(1, provider.singleTabCalls("Slow"))
            }
        }
    }
}
