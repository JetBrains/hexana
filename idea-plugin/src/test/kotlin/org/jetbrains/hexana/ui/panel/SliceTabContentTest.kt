package org.jetbrains.hexana.ui.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineExceptionHandler
import org.jetbrains.hexana.mcp.scripting.HexanaScriptDiagnostic
import org.jetbrains.hexana.mcp.scripting.HexanaScriptSessionClosedException
import org.jetbrains.hexana.mcp.scripting.SliceCellValue
import org.jetbrains.hexana.mcp.scripting.SlicePage
import org.jetbrains.hexana.mcp.scripting.SlicePageError
import org.jetbrains.hexana.mcp.scripting.SlicePageResult
import org.jetbrains.hexana.mcp.scripting.SliceRow
import org.jetbrains.hexana.shared.scripting.SliceColumn
import org.jetbrains.hexana.shared.scripting.SliceColumnType
import org.jetbrains.hexana.shared.scripting.SliceRegistrationInfo
import org.jetbrains.jewel.bridge.theme.SwingBridgeTheme
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Draws the real paged table of a script tab. The pages come from [Slice], which stands in for the script session:
 * GraalJS does not start in this module's tests.
 */
@RunWith(JUnit4::class)
class SliceTabContentTest : BasePlatformTestCase() {
    private val uiThread = QueueDispatcher()
    private var shown by mutableStateOf(true)
    private var selected by mutableIntStateOf(0)
    private var frames = 0L
    private val uncaught = CopyOnWriteArrayList<Throwable>()

    @Test
    fun firstLoad_showsEachRowOnce() = withTabs(Slice("a", total = 4, pageSize = 10)) { tabs ->
        tabs.settle(pages = 1)

        assertEquals(listOf("a0", "a1", "a2", "a3"), tabs.rows(0))
        assertEquals(listOf("a@0"), tabs.calls())
    }

    @Test
    fun loadMore_appendsTheNextPage() = withTabs(Slice("a", total = 4, pageSize = 2)) { tabs ->
        tabs.settle(pages = 1)
        tabs.clickLoadMore()

        assertEquals(listOf("a0", "a1", "a2", "a3"), tabs.rows(0))
        assertEquals(listOf("a@0", "a@2"), tabs.calls())
    }

    @Test
    fun returningToATab_fetchesNothingAndLoadMoreStillWorks() = withTabs(Slice("a", total = 6, pageSize = 2)) { tabs ->
        tabs.settle(pages = 1)
        tabs.leaveAndReturn()

        assertEquals(listOf("a0", "a1"), tabs.rows(0))
        assertEquals(listOf("a@0"), tabs.calls())

        tabs.clickLoadMore()

        assertEquals(listOf("a0", "a1", "a2", "a3"), tabs.rows(0))
        assertEquals(listOf("a@0", "a@2"), tabs.calls())
    }

    @Test
    fun leavingDuringAFetch_showsEachRowOnce() = withTabs(Slice("a", total = 2, pageSize = 10, heldAt = 0)) { tabs ->
        tabs.drawUntil { tabs.calls().isNotEmpty() }
        shown = false
        tabs.draw()
        val beforeReturn = tabs.calls().size
        shown = true
        // The first fetch is still held, so a new one is of the table that came back.
        tabs.drawUntil { tabs.calls().size > beforeReturn }
        tabs.release(0)
        tabs.settle(pages = 1)

        assertEquals(listOf("a0", "a1"), tabs.rows(0))
        // The page of the fetch that was left is dropped, so it is fetched a second time.
        assertEquals(listOf("a@0", "a@0"), tabs.calls())
    }

    @Test
    fun leavingDuringLoadMore_keepsTheLoadedRows() = withTabs(Slice("a", total = 4, pageSize = 2, heldAt = 2)) { tabs ->
        tabs.settle(pages = 1)
        val beforeLoadMore = tabs.calls().size
        tabs.pressLoadMore()
        tabs.drawUntil { tabs.calls().size > beforeLoadMore }
        shown = false
        tabs.draw()
        tabs.release(0)
        shown = true
        tabs.settle(pages = 1)

        assertEquals(listOf("a0", "a1"), tabs.rows(0))
        tabs.clickLoadMore()

        assertEquals(listOf("a0", "a1", "a2", "a3"), tabs.rows(0))
        assertEquals(listOf("a@0", "a@2", "a@2"), tabs.calls())
    }

    @Test
    fun switchingTabsDuringAFetch_loadsBoth() = withTabs(
        Slice("a", total = 2, pageSize = 10, heldAt = 0),
        Slice("b", total = 2, pageSize = 10),
    ) { tabs ->
        tabs.drawUntil { tabs.calls().isNotEmpty() }
        selected = 1
        tabs.drawUntil { tabs.rows(1).isNotEmpty() }
        tabs.release(0)
        selected = 0
        tabs.settle(pages = 2)

        assertEquals(listOf("a0", "a1"), tabs.rows(0))
        assertEquals(listOf("b0", "b1"), tabs.rows(1))
    }

    @Test
    fun error_isShownOnce() = withTabs(Slice("a", total = 4, pageSize = 10, fails = true)) { tabs ->
        tabs.settle(pages = 1)
        tabs.leaveAndReturn()

        assertEquals(listOf("script error: boom"), tabs.rows(0))
        assertEquals(listOf("a@0"), tabs.calls())
    }

    @Test
    fun tabWithoutRows_isFetchedOnce() = withTabs(Slice("a", total = 0, pageSize = 10)) { tabs ->
        tabs.settle(pages = 1)
        tabs.leaveAndReturn()

        assertEquals(emptyList<String>(), tabs.rows(0))
        assertEquals(listOf("a@0"), tabs.calls())
    }

    /** A script may return an empty page and still announce a next one. */
    @Test
    fun emptyPageWithANextOne_isNotFetchedAgainOnReturn() = withTabs(Slice("a", total = 4, pageSize = 0)) { tabs ->
        tabs.settle(pages = 1)
        tabs.leaveAndReturn()

        assertEquals(listOf("a@0"), tabs.calls())
    }

    @Test
    fun closedSessionOnFirstLoad_showsAnErrorRow() = withTabs(Slice("a", total = 4, pageSize = 2, closedAt = 0)) { tabs ->
        tabs.settle(pages = 1)

        assertEquals(listOf(CLOSED_ROW), tabs.rows(0))
    }

    @Test
    fun closedSessionOnLoadMore_keepsTheRowsAndShowsAnErrorRow() = withTabs(
        Slice("a", total = 4, pageSize = 2, closedAt = 2),
        Slice("b", total = 2, pageSize = 10),
    ) { tabs ->
        tabs.settle(pages = 1)
        tabs.clickLoadMore()

        assertEquals(listOf("a0", "a1", CLOSED_ROW), tabs.rows(0))

        // The view still works: another table loads.
        selected = 1
        tabs.settle(pages = 3)
        assertEquals(listOf("b0", "b1"), tabs.rows(1))
    }

    /** A cancellation is an IllegalStateException too, and must not become an error row. */
    @Test
    fun cancelledFetch_addsNoRow() = withTabs(Slice("a", total = 4, pageSize = 2, cancelledAt = 0)) { tabs ->
        tabs.drawUntil { tabs.calls().isNotEmpty() }
        repeat(50) {
            tabs.draw()
            Thread.sleep(5)
        }

        assertEquals(emptyList<String>(), tabs.rows(0))
    }

    private class Slice(
        val name: String,
        val total: Int,
        val pageSize: Int,
        /** The fetch of this offset waits for [release]. */
        val heldAt: Int? = null,
        val fails: Boolean = false,
        /** The fetch of this offset finds the session closed. */
        val closedAt: Int? = null,
        val cancelledAt: Int? = null,
    ) {
        val info = SliceRegistrationInfo(
            name = name,
            formats = emptyList(),
            params = emptyList(),
            columns = listOf(SliceColumn("id", SliceColumnType.STRING)),
        )

        val release = CountDownLatch(1)

        fun page(offset: Int): SlicePageResult {
            if (offset == heldAt) check(release.await(TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)) { "$name@$offset was not released" }
            if (offset == closedAt) throw HexanaScriptSessionClosedException()
            if (offset == cancelledAt) throw CancellationException("cancelled")
            if (fails) return SlicePageResult.Err(SlicePageError(HexanaScriptDiagnostic(code = "RUNTIME_ERROR", message = "boom")))
            val end = minOf(offset + pageSize, total)
            val rows = (offset until end).map { SliceRow(anchor = null, cells = listOf(SliceCellValue("$name$it"))) }
            return SlicePageResult.Ok(SlicePage(rows, nextOffset = end.takeIf { it < total }, total = total))
        }
    }

    private inner class Tabs(private val slices: List<Slice>, private val scene: ImageComposeScene) {
        private val models = slices.map { SliceTabModel(it.info) }
        private val calls = CopyOnWriteArrayList<String>()
        private val returned = AtomicInteger()

        /** Pages that reached a table. A fetch that was left is not among them. */
        private var applied = 0

        fun show() = scene.setContent {
            SwingBridgeTheme {
                if (shown) {
                    val model = models[selected]
                    SliceTabContent(
                        fetchPage = ::fetchPage,
                        consoleSnapshot = { emptyList() },
                        model = model,
                        sliceInfo = model.info,
                        hexState = null,
                        onConsoleFetched = { applied++ },
                    )
                }
            }
        }

        fun rows(tab: Int): List<String> = models[tab].rows.map { it.cells.first().text }

        /** The pages asked for, as `slice@offset`. */
        fun calls(): List<String> = calls.toList()

        private fun fetchPage(name: String, offset: Int, limit: Int): SlicePageResult {
            calls += "$name@$offset"
            try {
                return slices.single { it.name == name }.page(offset)
            } finally {
                returned.incrementAndGet()
            }
        }

        fun release(tab: Int) = slices[tab].release.countDown()

        fun draw() {
            Snapshot.sendApplyNotifications()
            uiThread.runTasks()
            uncaught.firstOrNull()?.let { throw AssertionError("uncaught in the composition: $it", it) }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            scene.render(frames++ * 16_000_000L).close()
        }

        /**
         * Draws until [pages] pages have reached a table and every fetch has returned, then until nothing has changed for
         * [QUIET_FRAMES] frames and [QUIET_NANOS], in which a fetch that nobody expects would show.
         */
        fun settle(pages: Int) {
            var seen: Any? = null
            var since = 0L
            var frames = 0
            drawUntil {
                val now = calls.size to applied
                if (now != seen || returned.get() != calls.size || applied < pages) {
                    seen = now
                    since = System.nanoTime()
                    frames = 0
                }
                ++frames > QUIET_FRAMES && System.nanoTime() - since > QUIET_NANOS
            }
        }

        fun leaveAndReturn() {
            val pages = applied
            shown = false
            draw()
            shown = true
            settle(pages)
        }

        fun clickLoadMore() {
            val pages = applied
            pressLoadMore()
            settle(pages + 1)
        }

        /** Clicks "Load more" until a fetch starts: the button is not there while the page before it is still loading. */
        fun pressLoadMore() {
            val before = calls.size
            drawUntil { (calls.size > before).also { started -> if (!started) click() } }
        }

        /** "Load more" is the last line of the tab, with its button at the left. */
        private fun click() {
            val at = Offset(14f, HEIGHT - 14f)
            scene.sendPointerEvent(PointerEventType.Move, at)
            scene.sendPointerEvent(
                PointerEventType.Press, at,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
            )
            draw()
            scene.sendPointerEvent(PointerEventType.Release, at, button = PointerButton.Primary)
            draw()
        }

        fun drawUntil(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS.toLong())
            do {
                draw()
                if (done()) return
                Thread.sleep(5)
            } while (System.nanoTime() < deadline)
            error("timed out, fetched: ${calls()}")
        }
    }

    private fun withTabs(vararg slices: Slice, test: (Tabs) -> Unit) {
        val scene = newDrawnScene(this, WIDTH, HEIGHT, uiThread + CoroutineExceptionHandler { _, e -> uncaught += e })
        try {
            val tabs = Tabs(slices.toList(), scene)
            tabs.show()
            test(tabs)
        } finally {
            // A test that failed may leave a fetch held, and with it an IO worker.
            slices.forEach { it.release.countDown() }
            scene.close()
        }
    }

    private companion object {
        const val WIDTH = 400
        const val HEIGHT = 300
        val QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(300)
        const val QUIET_FRAMES = 20
        const val CLOSED_ROW =
            "script error: The script was stopped, for example because it ran too long. Refresh the tab or reopen the file to run it again."
        const val TIMEOUT_MILLIS = 20_000
    }
}
