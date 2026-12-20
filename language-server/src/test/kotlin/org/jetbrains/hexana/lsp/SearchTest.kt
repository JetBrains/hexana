package org.jetbrains.hexana.lsp

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** `hexana/search`: forward and reverse hits from an offset, matches across read chunks, and `-1`. */
class SearchTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-search")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun LspTestClient.search(docId: String, pattern: ByteArray, from: Long, reverse: Boolean, timeoutMs: Long = 60_000): Long =
        docRequest("hexana/search", docId, timeoutMs) {
            put("pattern", Base64.getEncoder().encodeToString(pattern))
            put("from", from)
            put("reverse", reverse)
        }.okObject().wireLong("offset")

    private val needle = "NEEDLE-0123456789".encodeToByteArray()
    private val oneMiB = 1L shl 20
    private val size = 3 * oneMiB + 100

    /** Zeros with [needle] at the start, straddling the 1 MiB edge, at 2 MiB + 100, and ending the file. */
    private val offsets = listOf(0L, oneMiB - 5, 2 * oneMiB + 100, size - needle.size)

    private fun writeFile(): Path {
        val bytes = ByteArray(size.toInt())
        for (at in offsets) needle.copyInto(bytes, at.toInt())
        return Files.write(dir.resolve("search.bin"), bytes)
    }

    @Test
    fun `forward search finds the first match at or after from`() {
        val file = writeFile()
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertEquals(offsets[0], client.search(docId, needle, 0, reverse = false))
            assertEquals(offsets[1], client.search(docId, needle, 1, reverse = false))
            assertEquals(offsets[1], client.search(docId, needle, offsets[1], reverse = false), "from is inclusive")
            assertEquals(offsets[2], client.search(docId, needle, offsets[1] + 1, reverse = false))
            assertEquals(offsets[3], client.search(docId, needle, offsets[2] + 1, reverse = false))
            assertEquals(offsets[3], client.search(docId, needle, offsets[3], reverse = false))
            assertEquals(-1, client.search(docId, needle, offsets[3] + 1, reverse = false))
        }
    }

    @Test
    fun `reverse search finds the last match at or before from`() {
        val file = writeFile()
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertEquals(offsets[3], client.search(docId, needle, size, reverse = true), "from past the end is clamped")
            assertEquals(offsets[3], client.search(docId, needle, offsets[3], reverse = true), "from is inclusive")
            assertEquals(offsets[2], client.search(docId, needle, offsets[3] - 1, reverse = true))
            assertEquals(offsets[1], client.search(docId, needle, offsets[2] - 1, reverse = true))
            assertEquals(offsets[0], client.search(docId, needle, offsets[1] - 1, reverse = true))
            assertEquals(-1, client.search(docId, needle, offsets[0] - 1, reverse = true))
        }
    }

    @Test
    fun `a match straddling the 1 MiB edge is found in both directions`() {
        val file = writeFile()
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val straddle = offsets[1]
            assertEquals(true, straddle < oneMiB && straddle + needle.size > oneMiB, "the fixture really crosses the edge")
            assertEquals(straddle, client.search(docId, needle, 100, reverse = false))
            assertEquals(straddle, client.search(docId, needle, oneMiB + 10, reverse = true))
        }
    }

    @Test
    fun `an absent pattern gives -1 in both directions`() {
        val file = writeFile()
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            val absent = "NEEDLE-ABSENT".encodeToByteArray()
            assertEquals(-1, client.search(docId, absent, 0, reverse = false))
            assertEquals(-1, client.search(docId, absent, size, reverse = true))
        }
    }

    @Test
    fun `an unknown document is documentNotFound`() {
        startServer().use { client ->
            val reply = client.docRequest("hexana/search", "d9999") {
                put("pattern", Base64.getEncoder().encodeToString(needle))
                put("from", 0L)
                put("reverse", false)
            }
            ParityWire.assertFailed(reply, "documentNotFound")
        }
    }

    @Test
    fun `a marker past 2 GiB in a 3 GiB file is found in both directions`() {
        val big = LargeSparseElf.write(dir.resolve("big.elf"))
        startServer().use { client ->
            val docId = client.open(big.toString()).wireStr("docId")
            val twoGiB = 1L shl 31
            // Starting just before the 2 GiB edge, the scan crosses it on the way to the marker.
            assertEquals(LargeSparseElf.TEXT_OFFSET, client.search(docId, LargeSparseElf.MARKER, twoGiB - 5, reverse = false))
            assertEquals(LargeSparseElf.TEXT_OFFSET, client.search(docId, LargeSparseElf.MARKER, LargeSparseElf.SIZE, reverse = true))
            assertEquals(-1, client.search(docId, LargeSparseElf.MARKER, LargeSparseElf.TEXT_OFFSET + 1, reverse = false))
            val atMarker = client.search(docId, LargeSparseElf.MARKER, LargeSparseElf.TEXT_OFFSET, reverse = false)
            assertEquals(LargeSparseElf.TEXT_OFFSET, atMarker, "from is inclusive")
        }
    }
}
