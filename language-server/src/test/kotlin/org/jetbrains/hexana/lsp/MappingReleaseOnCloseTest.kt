package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonNull
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProvider
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** After `hexana/close` nothing holds the file: it can be deleted and replaced on every OS. */
class MappingReleaseOnCloseTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-release")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun copyOfElf(name: String = "sample.elf"): Path =
        Files.copy(ParityFixtures.create(dir, "ELF").path, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING)

    @Test
    fun `after close the file can be deleted and replaced and no mapping is left`() {
        val file = copyOfElf()
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertEquals(1, client.server.openMappingCount(), "one mapping for one open document")

            // Build the provider and a table first, so nothing the tabs hold can keep the file.
            client.docRequest("hexana/structure", docId, 60_000).ok()
            val tabs = ParityWire.resolveTabs(client, docId)
            val table = tabs.first { it.group == null && it.rowCount > 0 }
            ParityWire.fetchRows(client, docId, table.id, minOf(table.rowCount, 20))
            client.docRequest("hexana/readRange", docId) {
                put("offset", 0L)
                put("length", 64L)
            }.ok()

            val closed = client.docRequest("hexana/close", docId)
            assertTrue(closed.error == null && (closed.result == null || closed.result is JsonNull), "close gives null, got $closed")
            assertEquals(0, client.server.openMappingCount(), "no mapping after close")

            val replacement = Files.write(dir.resolve("replacement.bin"), ByteArray(300) { 7 })
            Files.delete(file)
            Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)
            assertEquals(300L, Files.size(file))

            // The path is usable again, and the server maps the new file.
            val reopened = client.open(file.toString())
            assertEquals(300L, reopened.wireLong("fileSize"))
            assertEquals(1, client.server.openMappingCount())
        }
    }

    @Test
    fun `each open document holds one mapping and each close releases its own`() {
        val first = copyOfElf("first.elf")
        val second = copyOfElf("second.elf")
        startServer().use { client ->
            val a = client.open(first.toString()).wireStr("docId")
            val b = client.open(second.toString()).wireStr("docId")
            val again = client.open(first.toString()).wireStr("docId")
            assertEquals(3, client.server.openMappingCount())
            client.docRequest("hexana/close", b).ok()
            assertEquals(2, client.server.openMappingCount())
            client.docRequest("hexana/close", a).ok()
            client.docRequest("hexana/close", again).ok()
            assertEquals(0, client.server.openMappingCount())
            Files.delete(first)
            Files.delete(second)
        }
    }

    /** One tab whose computation blocks for [sleepMs], and says when it started. */
    private class SlowTabs(private val started: CountDownLatch, private val sleepMs: Long) : TableTabsProvider {
        override fun tableTabs(provider: BinaryProvider): List<TableTabDescriptor> = emptyList()

        override fun availableTabNames(provider: BinaryProvider, context: TableTabsContext): Pair<List<String>, List<String>>? =
            listOf("Slow") to emptyList()

        override fun singleTab(name: String, provider: BinaryProvider, context: TableTabsContext): TableTabDescriptor? {
            started.countDown()
            Thread.sleep(sleepMs)
            return TableTabDescriptor("Slow", listOf(ColumnDescriptor("A") { CellValue(it) }), rowCount = 1)
        }
    }

    @Test
    fun `a tab resolution in flight at close is cancelled and the server keeps answering`() {
        val file = copyOfElf()
        val other = copyOfElf("other.elf")
        val started = CountDownLatch(1)
        startServer(testConfig(tabProviders = listOf(SlowTabs(started, sleepMs = 2_000)))).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val placeholder = ParityWire.placeholders(client, docId).single { it.wireStr("kind") != "remainder" }.wireStr("id")
            val (_, pending) = client.request("hexana/tab", LspTestClient.docParams(docId) { put("placeholderId", placeholder) })
            assertTrue(started.await(10, TimeUnit.SECONDS), "the slow tab never started")

            client.docRequest("hexana/close", docId, timeoutMs = 15_000).ok()
            assertEquals(0, client.server.openMappingCount(), "the mapping is released with a tab in flight")

            val reply = pending.get(15, TimeUnit.SECONDS)
            val error = reply.err()
            assertTrue(
                error.code == CANCELLED || (error.code == ParityWire.REQUEST_FAILED && error.kind == "documentNotFound"),
                "a cancelled tab replies -32800 or documentNotFound, got $error",
            )

            // The server answers the next document as if nothing happened.
            val next = client.open(other.toString()).wireStr("docId")
            val data = client.docRequest("hexana/readRange", next) {
                put("offset", 0L)
                put("length", 16L)
            }.okObject().wireStr("data")
            assertEquals(16, java.util.Base64.getDecoder().decode(data).size)
            client.docRequest("hexana/close", next).ok()
            Files.delete(file)
        }
    }

    private companion object {
        /** JSON-RPC code of a cancelled request. */
        const val CANCELLED = -32800
    }
}
