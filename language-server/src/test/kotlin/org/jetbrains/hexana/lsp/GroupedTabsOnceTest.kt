package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.placeholderIds
import org.jetbrains.hexana.lsp.LspTestSupport.string
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class GroupedTabsOnceTest {
    private val groups = listOf("G1", "G2", "G3")

    private fun provider() = InjectedTabsProvider(listOf("Plain"), groups).also { it.groupedDelayMs = 200 }

    @Test
    fun `resolving three group placeholders one after another computes groupedTabs once`() {
        LspTempDir().use { dir ->
            val provider = provider()
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                assertEquals(setOf("0:Plain", "0:G1", "0:G2", "0:G3", "0:+"), client.placeholderIds(docId).toSet())
                for (group in groups) {
                    val tabs = client.tab(docId, "0:$group").okObject()["tabs"]!!.jsonArray
                    assertEquals(1, tabs.size)
                    assertEquals("0:$group", tabs[0].jsonObject.string("id"))
                }
                assertEquals(1, provider.groupedTabsCalls.get())
            }
        }
    }

    @Test
    fun `resolving the group placeholders concurrently computes groupedTabs once`() {
        LspTempDir().use { dir ->
            val provider = provider()
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                val pending = groups.map { group ->
                    client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:$group") }).second
                }
                for (reply in pending) {
                    assertEquals(1, reply.get(10, TimeUnit.SECONDS).okObject()["tabs"]!!.jsonArray.size)
                }
                assertEquals(1, provider.groupedTabsCalls.get())
            }
        }
    }
}
