package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.placeholderIds
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import org.jetbrains.hexana.lsp.LspTestSupport.tableRows
import org.jetbrains.hexana.lsp.LspTestSupport.timed
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlowTabDoesNotBlockTest {
    @Test
    fun `one slow tab delays neither content nor the other tabs`() {
        LspTempDir().use { dir ->
            val provider = InjectedTabsProvider(listOf("Fast1", "Fast2", "Slow"))
            provider.delays["Slow"] = 5_000
            startServer(testConfig(tabProviders = listOf(provider))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                client.readRange(docId, 0, 16).ok() // warm up the byte path

                val (structure, structureMillis) = timed { client.docRequest("hexana/structure", docId) }
                structure.ok()
                assertTrue(structureMillis < 1_000, "structure took $structureMillis ms")

                val (ids, tabsMillis) = timed { client.placeholderIds(docId) }
                assertEquals(listOf("0:Fast1", "0:Fast2", "0:Slow"), ids.filterNot { it.endsWith(":+") })
                assertTrue("0:+" in ids, "the probing provider also lists its remainder placeholder: $ids")
                assertTrue(tabsMillis < 1_000, "tabs took $tabsMillis ms")

                val slowStart = System.nanoTime()
                val slow = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", "0:Slow") }).second
                Thread.sleep(100)
                assertFalse(slow.isDone)

                for (name in listOf("Fast1", "Fast2")) {
                    val (reply, millis) = timed { client.tab(docId, "0:$name") }
                    assertEquals(1, reply.okObject()["tabs"]!!.jsonArray.size)
                    assertTrue(millis < 1_000, "tab $name took $millis ms")
                }
                val (rows, rowsMillis) = timed { client.tableRows(docId, "0:Fast1") }
                assertEquals(5, rows.okObject()["rowCount"]!!.jsonPrimitive.int)
                assertTrue(rowsMillis < 1_000, "tableRows took $rowsMillis ms")

                val (read, readMillis) = timed { client.readRange(docId, 100, 64) }
                read.ok()
                assertTrue(readMillis < 200, "readRange during the slow resolution took $readMillis ms")
                assertFalse(slow.isDone, "the slow tab must still be computing")

                val slowReply = slow.get(15, TimeUnit.SECONDS)
                val slowMillis = (System.nanoTime() - slowStart) / 1_000_000
                assertEquals(1, slowReply.okObject()["tabs"]!!.jsonArray.size)
                assertTrue(slowMillis >= 4_900, "the slow tab answered after only $slowMillis ms")
            }
        }
    }
}
