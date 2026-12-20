package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.ParityWire.assertFailed
import org.jetbrains.hexana.lsp.ParityWire.read
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A zero-length file has no mapping, but is still a document: open, tabs and structure all answer. */
class ZeroLengthFileTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-empty")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun checkEmpty(name: String) {
        val file = Files.write(dir.resolve(name), ByteArray(0))
        startServer().use { client ->
            val opened = client.open(file.toString())
            val docId = opened.wireStr("docId")
            assertEquals(0L, opened.wireLong("fileSize"))
            assertEquals(name, opened.wireStr("fileName"))

            // Every placeholder resolves, or resolves to nothing, without an error.
            val placeholders = ParityWire.placeholders(client, docId)
            for (placeholder in placeholders) {
                val reply = client.docRequest("hexana/tab", docId, 60_000) { put("placeholderId", placeholder.wireStr("id")) }
                assertEquals(null, reply.error, "$name: placeholder ${placeholder.wireStr("id")} failed")
            }
            for (tab in ParityWire.resolveTabs(client, docId)) {
                if (tab.group != null || tab.rowCount == 0) continue
                ParityWire.fetchRows(client, docId, tab.id, tab.rowCount)
            }

            assertEquals(null, client.docRequest("hexana/structure", docId, 60_000).error, "$name: structure")
            assertFailed(read(client, docId, 0, 1), "outOfRange")
            assertFailed(read(client, docId, 0, 4096), "outOfRange")
            assertFailed(read(client, docId, 10, 1), "outOfRange")

            client.docRequest("hexana/close", docId).ok()
            assertEquals(0, client.server.openMappingCount())
            Files.delete(file)
        }
    }

    @Test
    fun `an empty file of no known format opens and every tab resolves or vanishes`() = checkEmpty("empty.bin")

    @Test
    fun `an empty wasm file opens and every tab resolves or vanishes`() = checkEmpty("empty.wasm")

    @Test
    fun `an empty file is never mapped`() {
        val file = Files.write(dir.resolve("empty.bin"), ByteArray(0))
        startServer().use { client ->
            client.open(file.toString())
            assertEquals(0, client.server.openMappingCount(), "a zero-length file gets no mapping")
        }
    }
}
