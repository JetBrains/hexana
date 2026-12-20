package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.jsonArray
import org.jetbrains.hexana.lsp.LspTestSupport.awaitCondition
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.timed
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConcurrentCloseTest {
    private val allowedKinds = setOf("documentNotFound", "fileChanged")

    private fun assertResultOrExpectedError(what: String, reply: RpcReply) {
        val error = reply.error ?: return
        val expected = error.code == -32800 || (error.code == -32803 && error.kind in allowedKinds)
        assertTrue(expected, "$what: unexpected error $error")
    }

    @Test
    fun `close racing reads, rows, tabs and idle release only yields results or the expected errors`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("A", "B", "Slow"))
            provider.delays["Slow"] = 300
            val file = dir.patternFile(size = 64 * 1024)
            val config = testConfig(tabProviders = listOf(provider), idleRelease = IdleReleasePolicy(true, 50))
            startServer(config).use { client ->
                repeat(6) { round ->
                    val docId = client.openDoc(file)
                    val calls = LinkedHashMap<String, CompletableFuture<RpcReply>>()
                    repeat(8) { i ->
                        calls["readRange#$i"] = client.request(
                            "hexana/readRange",
                            LspTestClient.docParams(docId) {
                                put("offset", i * 1000L)
                                put("length", 512)
                            },
                        ).second
                    }
                    repeat(4) { i ->
                        calls["tableRows#$i"] = client.request(
                            "hexana/tableRows",
                            LspTestClient.docParams(docId) {
                                put("tabId", "0:A")
                                put("from", i)
                                put("count", 2)
                            },
                        ).second
                    }
                    for (name in listOf("Slow", "B")) {
                        calls["tab $name"] = client.request(
                            "hexana/tab",
                            LspTestClient.docParams(docId) { put("placeholderId", "0:$name") },
                        ).second
                    }
                    // Close at a different point of the burst each round, so a release can also land first.
                    Thread.sleep(round * 20L)
                    assertNull(client.docRequest("hexana/close", docId).error, "close must succeed")

                    for ((name, future) in calls) assertResultOrExpectedError("round $round $name", future.get(10, TimeUnit.SECONDS))
                }

                // The server survived: another document is served.
                val docId = client.openDoc(file)
                client.readRange(docId, 0, 16).ok()
                assertEquals(0, client.shutdownAndExit())
            }
        }
    }

    @Test
    fun `a pending release does not make readRange wait for a slow tab`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Slow"))
            provider.delays["Slow"] = 1_500
            val config = testConfig(tabProviders = listOf(provider), idleRelease = IdleReleasePolicy(true, 100))
            startServer(config).use { client ->
                val docId = client.openDoc(dir.patternFile())
                client.readRange(docId, 0, 16).ok()
                awaitCondition("the first release") { client.server.openMappingCount() == 0 }

                val slow = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") }).second
                awaitCondition("the slow tab to start") { provider.singleTabCalls("Slow") == 1 }
                // Longer than the quiet period: a release is due, but a request is in flight.
                Thread.sleep(300)

                val (read, millis) = timed { client.readRange(docId, 0, 16) }
                read.ok()
                assertTrue(millis < 200, "readRange waited $millis ms behind the slow tab")
                assertFalse(slow.isDone)

                assertEquals(1, slow.get(10, TimeUnit.SECONDS).okObject()["tabs"]!!.jsonArray.size)
            }
        }
    }
}
