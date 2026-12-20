package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.namedPlaceholderIds
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import kotlin.test.Test
import kotlin.test.assertEquals

/** A probe that throws while the parse is fine: `hexana/tabs` answers `tabFailed`, and a retry lists the placeholders. */
class TabsFailureTest {
    private fun RpcError.message(): String = (data as JsonObject)["message"]!!.jsonPrimitive.content

    /** Advertises `P` and `Q`, or throws [PROBE_MESSAGE] from the probe while [failing] is set. */
    private class FlakyProbe : TableTabsProvider {
        @Volatile
        var failing: Boolean = true

        override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> = listOf(table("P"), table("Q"))

        override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>>? {
            if (failing) throw IllegalStateException(PROBE_MESSAGE)
            return listOf("P", "Q") to emptyList()
        }

        override fun singleTab(name: String, provider: BinaryProvider, context: TableTabsContext): TableTabDescriptor? =
            if (name == "P" || name == "Q") table(name) else null

        private fun table(name: String) = TableTabDescriptor(name, listOf(ColumnDescriptor("V") { CellValue(it) }), rowCount = 2)
    }

    @Test
    fun `a throwing probe gives tabFailed, and a retry after the fault is cleared lists the placeholders`() {
        LspTempDir().use { dir ->
            val probe = FlakyProbe()
            startServer(testConfig(tabProviders = listOf(InjectedTabsProvider(listOf("A")), probe))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                // The parse is fine.
                client.docRequest("hexana/structure", docId).okObject()

                val failed = client.docRequest("hexana/tabs", docId).err()
                assertEquals(-32803, failed.code)
                assertEquals("tabFailed", failed.kind, "a probe failure with a good parse is tabFailed, not parseFailed")
                assertEquals(PROBE_MESSAGE, failed.message())

                probe.failing = false
                assertEquals(listOf("0:A", "1:P", "1:Q"), client.namedPlaceholderIds(docId))
            }
        }
    }

    private companion object {
        const val PROBE_MESSAGE = "probe exploded"
    }
}
