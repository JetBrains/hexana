package org.jetbrains.hexana.lsp

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A 3 GiB sparse ELF: 64-bit offsets end to end. */
class LargeFileTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-large")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private val twoGiB = 1L shl 31

    private fun LspTestClient.readBytes(docId: String, offset: Long, length: Long): ByteArray =
        Base64.getDecoder().decode(
            docRequest("hexana/readRange", docId) {
                put("offset", offset)
                put("length", length)
            }.okObject().wireStr("data"),
        )

    @Test
    fun `a 3 GiB file opens with its real size`() {
        val big = LargeSparseElf.write(dir.resolve("big.elf"))
        startServer().use { client ->
            val opened = client.open(big.toString())
            assertEquals(LargeSparseElf.SIZE, opened.wireLong("fileSize"))
            assertEquals("big.elf", opened.wireStr("fileName"))
            assertTrue(opened.wireLong("fileSize") > Int.MAX_VALUE)
        }
    }

    @Test
    fun `readRange at 2_5 GiB returns the marker`() {
        val big = LargeSparseElf.write(dir.resolve("big.elf"))
        startServer().use { client ->
            val docId = client.open(big.toString()).wireStr("docId")
            assertTrue(LargeSparseElf.TEXT_OFFSET > twoGiB)
            val marker = client.readBytes(docId, LargeSparseElf.TEXT_OFFSET, LargeSparseElf.MARKER.size.toLong())
            assertContentEquals(LargeSparseElf.MARKER, marker)

            // A page that starts before the marker and contains it.
            val page = client.readBytes(docId, LargeSparseElf.TEXT_OFFSET - 16, 64)
            assertContentEquals(LargeSparseElf.MARKER, page.copyOfRange(16, 16 + LargeSparseElf.MARKER.size))
            assertContentEquals(ByteArray(16), page.copyOfRange(0, 16))

            // The last bytes of the file, past 3 GiB, are clipped at the end.
            val tail = client.readBytes(docId, LargeSparseElf.SIZE - 4, 100)
            assertEquals(4, tail.size)
        }
    }

    @Test
    fun `the Sections row for the text section is past 2 GiB`() {
        val big = LargeSparseElf.write(dir.resolve("big.elf"))
        startServer().use { client ->
            val docId = client.open(big.toString()).wireStr("docId")
            // ELF has no name probe, so there is no Sections placeholder: the native tabs arrive through one
            // provider placeholder. Expand it and pick the resolved TabInfo titled Sections.
            val providerPlaceholders = ParityWire.placeholders(client, docId).filter { it.wireStr("kind") == "provider" }
            assertTrue(providerPlaceholders.isNotEmpty(), "an ELF lists a provider placeholder")
            val resolved = ParityWire.resolveTabs(client, docId) { it.wireStr("kind") == "provider" }
            val sections = assertNotNull(
                resolved.singleOrNull { it.title == "Sections" },
                "exactly one resolved tab titled Sections in ${resolved.map { it.title }}",
            )
            val nameColumn = sections.columnNames.indexOf("Name")
            assertTrue(nameColumn >= 0, "Sections columns: ${sections.columnNames}")

            val rows = ParityWire.fetchRows(client, docId, sections.id, sections.rowCount)
            val text = assertNotNull(
                rows.firstOrNull { row ->
                    row.wireObjects("cells")[nameColumn].wireStr("text") == ".text"
                },
                "no .text row in the Sections tab",
            )
            val selection = assertNotNull(text.wireObjectOrNull("selection"), "the .text row selects its bytes")
            assertEquals(LargeSparseElf.TEXT_OFFSET, selection.wireLong("offset"))
            assertTrue(selection.wireLong("offset") > twoGiB)
            assertEquals(LargeSparseElf.MARKER.size.toLong(), selection.wireLong("size"))
        }
    }

    @Test
    fun `the structure of a 3 GiB file lists the text section past 2 GiB`() {
        val big = LargeSparseElf.write(dir.resolve("big.elf"))
        startServer().use { client ->
            val docId = client.open(big.toString()).wireStr("docId")
            val result = client.docRequest("hexana/structure", docId, 60_000).okObject()
            val text = assertNotNull(
                result.wireObjects("structureRanges").firstOrNull { it.wireStr("label") == ".text" },
                "no .text structure range",
            )
            assertEquals(LargeSparseElf.TEXT_OFFSET, text.wireLong("offset"))
        }
    }
}
