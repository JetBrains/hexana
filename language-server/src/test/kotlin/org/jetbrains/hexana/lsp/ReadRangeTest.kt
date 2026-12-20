package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.ParityWire.assertFailed
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** `hexana/readRange`: bytes, clipping at the end of the file, and the three failures. */
class ReadRangeTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-read")
    private val content: ByteArray = ParityFixtures.pseudoRandom(2 * 1024 * 1024 + 12_345)
    private val file: Path = Files.write(dir.resolve("data.bin"), content)

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun LspTestClient.read(docId: String, offset: Long, length: Long): RpcReply =
        docRequest("hexana/readRange", docId) {
            put("offset", offset)
            put("length", length)
        }

    private fun RpcReply.bytes(): ByteArray = Base64.getDecoder().decode(okObject().wireStr("data"))

    @Test
    fun `open reports the name and the size`() {
        startServer().use { client ->
            val opened = client.open(file.toString())
            assertEquals("data.bin", opened.wireStr("fileName"))
            assertEquals(content.size.toLong(), opened.wireLong("fileSize"))
        }
    }

    @Test
    fun `bytes equal the file`() {
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val cases = listOf(
                0L to 1L,
                0L to 16L,
                65_530L to 20L, // across the 64 KiB page edge
                12_345L to 1_000_000L,
                0L to 1_048_576L, // the largest allowed read
                1_048_000L to 1_048_576L,
                content.size - 4096L to 4096L,
            )
            for ((offset, length) in cases) {
                val reply = client.read(docId, offset, length)
                assertEquals(offset, reply.okObject().wireLong("offset"), "offset echoed for $offset+$length")
                val expected = content.copyOfRange(offset.toInt(), (offset + length).toInt())
                assertContentEquals(expected, reply.bytes(), "bytes at $offset+$length")
            }
        }
    }

    @Test
    fun `a read past the end is clipped`() {
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val size = content.size

            val tail = client.read(docId, size - 10L, 1000)
            assertContentEquals(content.copyOfRange(size - 10, size), tail.bytes())
            assertEquals(size - 10L, tail.okObject().wireLong("offset"))

            val last = client.read(docId, size - 1L, 4096)
            assertContentEquals(byteArrayOf(content.last()), last.bytes())

            val big = client.read(docId, size - 500_000L, 1_048_576)
            assertContentEquals(content.copyOfRange(size - 500_000, size), big.bytes())
        }
    }

    @Test
    fun `a read longer than 1 MiB is tooLarge`() {
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertFailed(client.read(docId, 0, 1_048_577), "tooLarge")
            assertFailed(client.read(docId, 0, 100L * 1024 * 1024), "tooLarge")
            // The server is still fine.
            assertEquals(16, client.read(docId, 0, 16).bytes().size)
        }
    }

    @Test
    fun `an offset at or past the end is outOfRange`() {
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val size = content.size.toLong()
            assertFailed(client.read(docId, size, 1), "outOfRange")
            assertFailed(client.read(docId, size + 1, 16), "outOfRange")
            assertFailed(client.read(docId, 1L shl 40, 16), "outOfRange")
            assertEquals(1, client.read(docId, size - 1, 1).bytes().size)
        }
    }

    @Test
    fun `an unknown or closed document is documentNotFound`() {
        startServer().use { client ->
            assertFailed(client.read("d9999", 0, 16), "documentNotFound")
            val docId = client.open(file.toString()).wireStr("docId")
            assertEquals(16, client.read(docId, 0, 16).bytes().size)
            client.docRequest("hexana/close", docId).ok()
            assertFailed(client.read(docId, 0, 16), "documentNotFound")
        }
    }
}
