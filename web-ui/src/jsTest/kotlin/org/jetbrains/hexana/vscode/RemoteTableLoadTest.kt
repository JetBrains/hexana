package org.jetbrains.hexana.vscode

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Row loading of one remote tab: pages of 5,000 up to 50,000, with progress, a cap notice and a retry. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteTableLoadTest {
    private val fake = FakeRemoteClient()
    private val gates = Gates()
    private val tabId = "0:Symbols"

    private fun key(from: Int) = "rows@$from"

    private fun TestScope.loader(rowCount: Int): RemoteTableLoader {
        fake.handlers[RemoteMethods.TABLE_ROWS] = { params ->
            gates.call(key(params.str("from").toInt()))
        }
        return RemoteTableLoader(fake, backgroundScope, tabId, rowCount)
    }

    private fun page(rowCount: Int, from: Int, count: Int = REMOTE_TABLE_PAGE_SIZE) = rowsResult(tabId, rowCount, from, count)

    @Test
    fun theConstantsAreFiveThousandAndFiftyThousand() {
        assertEquals(5_000, REMOTE_TABLE_PAGE_SIZE)
        assertEquals(50_000, REMOTE_TABLE_ROW_CAP)
    }

    @Test
    fun theFirstPageShowsLoadingRowsAndNoTable() = runTest {
        val loader = loader(12_000)
        loader.start()
        runCurrent()

        assertEquals(RemoteTableStatus.LoadingFirstPage, loader.status)
        assertEquals("Loading rows…", loader.bodyText)
        assertEquals(emptyList(), loader.rows)
        assertEquals(listOf(0), fake.rowRequestStarts())
        assertEquals(listOf(REMOTE_TABLE_PAGE_SIZE), fake.rowRequestCounts())
        assertEquals(tabId, fake.requests.single().second.str("tabId"))
    }

    @Test
    fun pagesFollowOneAfterTheOtherAndTheLastIsShort() = runTest {
        val loader = loader(12_000)
        loader.start()
        runCurrent()

        gates.answer(key(0), page(12_000, 0))
        runCurrent()
        assertEquals(listOf(0, 5_000), fake.rowRequestStarts())
        gates.answer(key(5_000), page(12_000, 5_000))
        runCurrent()
        assertEquals(listOf(0, 5_000, 10_000), fake.rowRequestStarts())
        assertEquals(2_000, fake.rowRequestCounts().last())
        gates.answer(key(10_000), page(12_000, 10_000, 2_000))
        runCurrent()

        assertEquals(RemoteTableStatus.Complete, loader.status)
        assertEquals(12_000, loader.rows.size)
        assertEquals("row11999", loader.rows.last().getValue("cells").jsonArray[0].jsonObject.str("text"))
        assertNull(loader.bodyText)
        assertNull(loader.prologue)
    }

    @Test
    fun progressIsShownWithThousandsSeparatorsWhileMoreRowsComeIn() = runTest {
        val loader = loader(42_113)
        loader.start()
        runCurrent()

        gates.answer(key(0), page(42_113, 0))
        runCurrent()
        assertEquals(RemoteTableStatus.LoadingMore, loader.status)
        assertEquals("Loading rows: 5,000 of 42,113…", loader.prologue)
        assertNull(loader.bodyText, "the loaded rows are shown")

        gates.answer(key(5_000), page(42_113, 5_000))
        runCurrent()
        assertEquals("Loading rows: 10,000 of 42,113…", loader.prologue)
    }

    @Test
    fun theProgressLineGoesWhenTheLastPageLands() = runTest {
        val loader = loader(7_000)
        loader.start()
        runCurrent()
        gates.answer(key(0), page(7_000, 0))
        runCurrent()
        assertEquals("Loading rows: 5,000 of 7,000…", loader.prologue)
        gates.answer(key(5_000), page(7_000, 5_000, 2_000))
        runCurrent()

        assertNull(loader.prologue)
        assertEquals(7_000, loader.rows.size)
    }

    @Test
    fun aTableOverTheCapLoadsTenPagesAndSaysSo() = runTest {
        val total = 1_204_331
        val loader = loader(total)
        loader.start()
        runCurrent()
        for (from in 0 until REMOTE_TABLE_ROW_CAP step REMOTE_TABLE_PAGE_SIZE) {
            gates.answer(key(from), page(total, from))
            runCurrent()
        }

        assertEquals(RemoteTableStatus.Complete, loader.status)
        assertEquals(REMOTE_TABLE_ROW_CAP, loader.rows.size)
        assertEquals((0 until REMOTE_TABLE_ROW_CAP step REMOTE_TABLE_PAGE_SIZE).toList(), fake.rowRequestStarts())
        assertTrue(fake.rowRequestCounts().all { it == REMOTE_TABLE_PAGE_SIZE })
        assertEquals(
            "Showing the first 50,000 of 1,204,331 rows. Sorting and search apply to these rows only.",
            loader.prologue,
        )
    }

    @Test
    fun aTableOfExactlyTheCapHasNoNotice() = runTest {
        val loader = loader(REMOTE_TABLE_ROW_CAP)
        loader.start()
        runCurrent()
        for (from in 0 until REMOTE_TABLE_ROW_CAP step REMOTE_TABLE_PAGE_SIZE) {
            gates.answer(key(from), page(REMOTE_TABLE_ROW_CAP, from))
            runCurrent()
        }

        assertEquals(RemoteTableStatus.Complete, loader.status)
        assertNull(loader.prologue)
    }

    @Test
    fun aTableWithNoRowsSendsNothing() = runTest {
        val loader = loader(0)
        loader.start()
        runCurrent()

        assertEquals(emptyList(), fake.requests)
        assertEquals(RemoteTableStatus.Complete, loader.status)
        assertNull(loader.bodyText)
        assertNull(loader.prologue)
    }

    @Test
    fun aFailedPageShowsTheErrorAndNoPartialTable() = runTest {
        val loader = loader(12_000)
        loader.start()
        runCurrent()
        gates.answer(key(0), page(12_000, 0))
        runCurrent()
        assertEquals(5_000, loader.rows.size)

        gates.fail(key(5_000), "tabFailed", "boom")
        runCurrent()

        assertEquals(RemoteTableStatus.Failed, loader.status)
        assertEquals("Could not load rows: boom.", loader.bodyText)
        assertEquals(emptyList(), loader.rows)
        assertNull(loader.prologue)
        assertEquals(listOf(0, 5_000), fake.rowRequestStarts(), "nothing after the failed page")
    }

    @Test
    fun aFailedFirstPageIsAFailureToo() = runTest {
        val loader = loader(100)
        loader.start()
        runCurrent()
        gates.fail(key(0), "ioError", "Input/output error")
        runCurrent()

        assertEquals(RemoteTableStatus.Failed, loader.status)
        assertEquals("Could not load rows: Input/output error.", loader.bodyText)
    }

    @Test
    fun retryLoadsAgainFromRowZero() = runTest {
        val loader = loader(12_000)
        loader.start()
        runCurrent()
        gates.answer(key(0), page(12_000, 0))
        runCurrent()
        gates.fail(key(5_000), "tabFailed", "boom")
        runCurrent()

        loader.retry()
        runCurrent()
        assertEquals(RemoteTableStatus.LoadingFirstPage, loader.status)
        assertEquals("Loading rows…", loader.bodyText)
        assertEquals(listOf(0, 5_000, 0), fake.rowRequestStarts())

        gates.answer(key(0), page(12_000, 0))
        runCurrent()
        gates.answer(key(5_000), page(12_000, 5_000))
        runCurrent()
        gates.answer(key(10_000), page(12_000, 10_000, 2_000))
        runCurrent()
        assertEquals(RemoteTableStatus.Complete, loader.status)
        assertEquals(12_000, loader.rows.size)
    }

    @Test
    fun theSortAndTheSelectedRowSurviveAppendedPages() = runTest {
        val loader = loader(12_000)
        loader.start()
        runCurrent()
        gates.answer(key(0), page(12_000, 0))
        runCurrent()

        loader.sortColumn = 2
        loader.sortAscending = false
        loader.selectedRow = 4_321
        val firstPageRows = loader.rows.toList()

        gates.answer(key(5_000), page(12_000, 5_000))
        runCurrent()
        gates.answer(key(10_000), page(12_000, 10_000, 2_000))
        runCurrent()

        assertEquals(2, loader.sortColumn)
        assertEquals(false, loader.sortAscending)
        assertEquals(4_321, loader.selectedRow)
        assertEquals(12_000, loader.rows.size)
        // Rows only append: every index shown before still names the same row.
        firstPageRows.forEachIndexed { i, row -> assertSame(row, loader.rows[i]) }
    }
}
