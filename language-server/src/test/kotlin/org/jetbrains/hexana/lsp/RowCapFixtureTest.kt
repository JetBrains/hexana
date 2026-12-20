package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.LspTestSupport.tableRows
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The fixture for the 50,000-row cap ([ManySymbolsElf], about 60,000 symbols): its `Symbols` tab, found by
 * expanding the native provider placeholder, has more than 50,000 rows, and pages of 5,000 rows load from the
 * start, past the cap and at the end.
 */
class RowCapFixtureTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-rowcap")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    @Test
    fun `the Symbols tab of the many-symbols ELF has more than 50,000 rows and pages of 5,000 load`() {
        val elf = ManySymbolsElf.write(dir.resolve("many-symbols.elf"))
        startServer().use { client ->
            val docId = client.open(elf.toString()).wireStr("docId")
            val tabs = ParityWire.resolveTabs(client, docId) { it.wireStr("kind") == "provider" }
            val symbols = assertNotNull(tabs.singleOrNull { it.title == "Symbols" }, "a Symbols tab in ${tabs.map { it.title }}")
            assertTrue(symbols.rowCount > 50_000, "Symbols rowCount ${symbols.rowCount} must exceed the 50,000-row cap")
            assertTrue(symbols.rowCount >= ManySymbolsElf.SYMBOL_COUNT, "every generated symbol is a row: ${symbols.rowCount}")

            for (from in listOf(0, 45_000, 50_000, symbols.rowCount - 1_234)) {
                val page = client.tableRows(docId, symbols.id, from = from, count = PAGE).okObject()
                assertEquals(symbols.rowCount, page.wireInt("rowCount"), "rowCount echoed at $from")
                assertEquals(minOf(PAGE, symbols.rowCount - from), page.wireObjects("rows").size, "rows in the page at $from")
            }

            // A page larger than maxRowsPerPage is refused.
            val tooLarge = client.tableRows(docId, symbols.id, from = 0, count = PAGE + 1).err()
            assertEquals("tooLarge", tooLarge.kind)
        }
    }

    private companion object {
        const val PAGE = 5_000
    }
}
