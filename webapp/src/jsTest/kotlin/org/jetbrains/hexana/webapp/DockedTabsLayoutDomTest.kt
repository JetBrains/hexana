package org.jetbrains.hexana.webapp

import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import org.jetbrains.compose.web.renderComposable
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.providers.nativeOrGenericBinaryProvider
import org.jetbrains.hexana.vscode.BinaryEditorContent
import org.jetbrains.hexana.vscode.Host
import org.jetbrains.hexana.vscode.LocalHost
import org.jetbrains.hexana.vscode.LocalTabsPanelDock
import org.jetbrains.hexana.vscode.TabsPanelDock
import org.jetbrains.hexana.vscode.computeExtraTabs
import org.jetbrains.hexana.vscode.PanelTab
import org.jetbrains.hexana.vscode.TableTabContent
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.ColumnWidth
import org.jetbrains.hexana.shared.TableTabDescriptor
import androidx.compose.runtime.mutableStateOf
import org.khronos.webgl.Int8Array
import org.w3c.fetch.RequestInit
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLStyleElement
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import org.w3c.fetch.Response
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private var dockedDomRootSequence = 0

/**
 * The analysis tabs docked to the right of the hex view (VS Code's `hexana.tabsPanelPosition`), laid
 * out by the browser with the real `editor.css`: a narrow panel must keep tables and the IL listing
 * readable and let them scroll sideways, and expanding must leave only a strip of the hex view.
 */
@OptIn(DelicateCoroutinesApi::class)
class DockedTabsLayoutDomTest {

    @Test
    fun dockedPanelListsTabsVerticallyOnItsRightEdge(): Promise<Unit> = GlobalScope.promise {
        withDockedEditor { root ->
            val panel = awaitElement(root, "the docked panel") { root.querySelector(".hexana-panel-docked-right") as? HTMLElement }
            val list = awaitElement(root, "the vertical tab list") { root.querySelector(".hexana-vertical-tab-list") as? HTMLElement }
            val content = panel.querySelector(".hexana-tab-content") as HTMLElement
            assertTrue(list.rect().left >= content.rect().right - 1, "tab list ${list.rect().left} is not right of the content ${content.rect().right}")
            assertTrue(panel.rect().right >= root.rect().right - 1, "panel does not reach the right edge")
            assertNotNull(verticalTab(root, "Methods"))
            assertNotNull(verticalTab(root, "IL Disassembly"))
        }
    }

    @Test
    fun narrowPanelKeepsTableColumnsReadableAndScrollsSideways(): Promise<Unit> = GlobalScope.promise {
        withDockedEditor { root ->
            awaitElement(root, "the Methods tab") { verticalTab(root, "Methods") }.click()
            val headers = awaitList(root, "the Methods table headers") { elements(root, ".hexana-panel-docked-right th.panel-th") }
            // Only the shown table: a tab can keep other, hidden tables in the DOM.
            val labelled = headers.filter { it.textContent.orEmpty().trim().isNotEmpty() && it.rect().height > 0 }
            val heights = labelled.map { it.rect().height }
            assertTrue(heights.max() - heights.min() < 1.0, "header heights differ (wrapped?): $heights")
            for (th in labelled) {
                assertTrue(th.rect().width >= MIN_READABLE_COLUMN_PX, "column '${th.textContent}' is ${th.rect().width}px wide")
            }
            val table = headers.first().closest("table") as HTMLElement
            val scroller = table.parentElement as HTMLElement
            // The default docked width cannot fit every column: the table must be wider than its
            // viewport and the viewport must actually scroll to it.
            assertTrue(table.rect().width > scroller.clientWidth, "table ${table.rect().width}px fits ${scroller.clientWidth}px; the test no longer exercises overflow")
            scroller.scrollLeft = 10_000.0
            delay(20)
            assertTrue(scroller.scrollLeft > 0, "the table viewport does not scroll sideways")
        }
    }

    @Test
    fun narrowPanelKeepsIlLinesOnOneRow(): Promise<Unit> = GlobalScope.promise {
        withDockedEditor { root ->
            awaitElement(root, "the IL Disassembly tab") { verticalTab(root, "IL Disassembly") }.click()
            // The row itself: the innermost element holding the whole header text.
            val header = awaitElement(root, "a type header") {
                elements(root, ".hexana-panel-docked-right .hexana-tab-content div")
                    .filter { it.textContent.orEmpty().contains("class Hexana.Sample.Greeter") && it.children.length >= 3 }
                    .minByOrNull { it.textContent.orEmpty().length * 100_000 + it.querySelectorAll("div").length }
                    ?.takeIf { it.querySelectorAll("div").length == 0 }
            }
            // A fixed-height virtualized row: content taller than the row would spill over the next one.
            assertTrue(header.scrollHeight <= header.clientHeight + 1, "type header wraps: ${header.scrollHeight}px in ${header.clientHeight}px")
            for (i in 0 until header.children.length) {
                val span = header.children.item(i) as HTMLElement
                assertTrue(span.rect().height <= header.clientHeight + 1, "'${span.textContent}' wraps to ${span.rect().height}px")
            }
        }
    }

    @Test
    fun draggingTheDividerThereAndBackRestoresTheWidth(): Promise<Unit> = GlobalScope.promise {
        withDockedEditor { root ->
            val panel = awaitElement(root, "the docked panel") { root.querySelector(".hexana-panel-docked-right") as? HTMLElement }
            val divider = awaitElement(root, "the column divider") { root.querySelector(".hexana-resize-divider-column") as? HTMLElement }
            val before = panel.rect().width
            val x = divider.rect().left + 2
            val y = divider.rect().top + 50
            divider.dispatchEvent(MouseEvent("mousedown", MouseEventInit(bubbles = true, cancelable = true, button = 0, clientX = x.toInt(), clientY = y.toInt())))
            afterFrame() // the divider listens for moves once the drag effect has run
            for (dx in listOf(1, 0, 1, 0, 1, 0)) {
                window.dispatchEvent(MouseEvent("mousemove", MouseEventInit(bubbles = true, cancelable = true, clientX = x.toInt() + dx, clientY = y.toInt())))
                afterFrame()
            }
            window.dispatchEvent(MouseEvent("mouseup", MouseEventInit(bubbles = true)))
            afterFrame()
            assertEquals(before, panel.rect().width, "a drag that ends where it started changed the panel width")
        }
    }

    @Test
    fun expandingLeavesOnlyAStripOfTheHexView(): Promise<Unit> = GlobalScope.promise {
        withDockedEditor { root ->
            val panel = awaitElement(root, "the docked panel") { root.querySelector(".hexana-panel-docked-right") as? HTMLElement }
            val expand = awaitElement(root, "the expand button") {
                root.querySelector("[title='Expand the tabs over the hex view']") as? HTMLElement
            }
            expand.click()
            awaitElement(root, "the restore button") { root.querySelector("[title='Restore the hex view']") as? HTMLElement }
            delay(50)
            val hexColumnWidth = panel.rect().left - root.rect().left
            assertTrue(hexColumnWidth in 8.0..20.0, "the hex view keeps ${hexColumnWidth}px")

            // Dragging from the expanded state starts at the panel's real width, not the stored one.
            val expandedWidth = panel.rect().width
            val divider = root.querySelector(".hexana-resize-divider-column") as HTMLElement
            val x = divider.rect().left.toInt() + 2
            val y = divider.rect().top.toInt() + 50
            divider.dispatchEvent(MouseEvent("mousedown", MouseEventInit(bubbles = true, cancelable = true, button = 0, clientX = x, clientY = y)))
            afterFrame() // the divider listens for moves once the drag effect has run
            for (dx in listOf(25, 50, 75, 100)) {
                window.dispatchEvent(MouseEvent("mousemove", MouseEventInit(bubbles = true, cancelable = true, clientX = x + dx, clientY = y)))
                afterFrame()
            }
            window.dispatchEvent(MouseEvent("mouseup", MouseEventInit(bubbles = true)))
            afterFrame()
            assertEquals(expandedWidth - 100, panel.rect().width, "a drag from the expanded state did not start at its width")
            assertNotNull(root.querySelector("[title='Expand the tabs over the hex view']"), "dragging did not end the expanded state")
        }
    }
}


/** A large virtualized table must keep showing rows when the panel is re-docked mid-scroll. */
@OptIn(DelicateCoroutinesApi::class)
class DockedTabsRedockDomTest {

    @Test
    fun scrolledTableStillShowsRowsAfterRedocking(): Promise<Unit> = GlobalScope.promise {
        val onRight = mutableStateOf(false)
        val bigTable = TableTabDescriptor(
            name = "Big",
            columns = listOf(
                ColumnDescriptor("Name", ColumnWidth.Fill()) { i -> CellValue("row $i") },
                ColumnDescriptor("Value", ColumnWidth.Measured("0000000")) { i -> CellValue(i, i.toString()) },
            ),
            rowCount = 5000,
        )
        val extraTabs = listOf(
            PanelTab("Big") { sel -> TableTabContent(bigTable, sel) },
            PanelTab("Plain") { _ -> org.jetbrains.compose.web.dom.Text("not a table") },
        )
        withEditor(
            content = { provider ->
                CompositionLocalProvider(
                    LocalHost provides LayoutTestHost(),
                    LocalTabsPanelDock provides TabsPanelDock(onRight.value) { onRight.value = it },
                ) {
                    BinaryEditorContent(fileName = "sample-clr.exe", provider = provider, extraTabs = extraTabs, initialActiveTab = "Big")
                }
            },
        ) { root ->
            awaitElement(root, "the Big table") { visibleRows(root).takeIf { it.isNotEmpty() } }
            val scroller = tableScroller(root)
            scroller.scrollTop = scroller.scrollHeight * 0.6
            scroller.dispatchEvent(org.w3c.dom.events.Event("scroll"))
            awaitElement(root, "rows far down the table") {
                visibleRows(root).firstOrNull { (it.textContent.orEmpty().substringAfter("row ").takeWhile(Char::isDigit).toIntOrNull() ?: 0) > 1000 }
            }

            for (dock in listOf(true, false, true)) {
                onRight.value = dock
                delay(100)
                val rows = visibleRows(root)
                val sc = tableScroller(root)
                val rendered = elements(sc, "tbody tr").filter { it.textContent.orEmpty().contains("row ") }
                assertTrue(
                    rows.isNotEmpty(),
                    "no table row is visible after docking ${if (dock) "right" else "below"}: scrollTop=${sc.scrollTop} " +
                        "clientHeight=${sc.clientHeight} scrollHeight=${sc.scrollHeight}, rendered " +
                        "${rendered.firstOrNull()?.textContent} .. ${rendered.lastOrNull()?.textContent} (${rendered.size})",
                )
                // Not just some rows: the same place in the table, since the elements were not moved.
                val firstShown = rows.first().textContent.orEmpty().substringAfter("row ").takeWhile(Char::isDigit).toInt()
                assertTrue(firstShown > 1000, "the table jumped back to row $firstShown after docking ${if (dock) "right" else "below"}")
            }
        }
    }
}

/** One scroll of a large virtualized table must stay where it was put — no drift once input stops. */
@OptIn(DelicateCoroutinesApi::class)
class LargeTableScrollDomTest {

    @Test
    fun scrollSettlesInsteadOfDrifting(): Promise<Unit> = GlobalScope.promise { assertScrollSettles(tree = false) }

    /** Tree tables (expandable rows, e.g. Types) have their own virtual window. */
    @Test
    fun treeTableScrollSettlesInsteadOfDrifting(): Promise<Unit> = GlobalScope.promise { assertScrollSettles(tree = true) }

    private suspend fun assertScrollSettles(tree: Boolean) {
        val bigTable = TableTabDescriptor(
            name = "Big",
            columns = listOf(
                ColumnDescriptor("Name", ColumnWidth.Fill()) { i -> CellValue("row $i") },
                ColumnDescriptor("Value", ColumnWidth.Measured("0000000")) { i -> CellValue(i, i.toString()) },
            ),
            rowCount = 5000,
            childrenProvider = if (tree) ({ _ -> null }) else null,
        )
        val extraTabs = listOf(PanelTab("Big") { sel -> TableTabContent(bigTable, sel) })
        withEditor(
            content = { provider ->
                CompositionLocalProvider(LocalHost provides LayoutTestHost()) {
                    BinaryEditorContent(fileName = "sample-clr.exe", provider = provider, extraTabs = extraTabs, initialActiveTab = "Big")
                }
            },
        ) { root ->
            awaitElement(root, "the Big table") { visibleRows(root).takeIf { it.isNotEmpty() } }
            val scroller = tableScroller(root)
            val rowHeight = visibleRows(root).first().rect().height
            // Wheel-like steps; after each one the position must stay where it was put. A virtual
            // window whose spacers disagree with the real row height shifts the content under the
            // browser's scroll anchoring, which "corrects" scrollTop, which moves the window again.
            for (step in 1..5) {
                val target = scroller.scrollTop + 600.0
                scroller.scrollTop = target
                val trace = ArrayList<Double>()
                repeat(6) {
                    afterFrame()
                    trace += scroller.scrollTop
                }
                assertTrue(
                    trace.all { kotlin.math.abs(it - target) < 1.0 },
                    "step $step: scrollTop kept moving after being set to $target (rows are ${rowHeight}px): $trace",
                )
            }
        }
    }
}

/** The "Sections" tab of a component: table and counts side by side where they fit, below each other where not. */
@OptIn(DelicateCoroutinesApi::class)
class SectionsTabLayoutDomTest {

    @Test
    fun tableAndCountsAreReadableInADockedPanel(): Promise<Unit> = GlobalScope.promise {
        for (sample in listOf(PartialComponentSamples.IMPORTS, PartialComponentSamples.SOUND)) {
            withSections(sample, onRight = true) { table, card ->
                val scroller = table.parentElement as HTMLElement
                val (needed, available) = scroller.scrollWidth to scroller.clientWidth
                assertTrue(needed <= available, "the ${needed}px table is in ${available}px")
                for (cell in elements(table, "th, td")) {
                    assertTrue(cell.scrollWidth <= cell.clientWidth, "'${cell.textContent}' is cut to ${cell.clientWidth}px")
                }
                assertTrue(card.rect().top >= table.rect().bottom, "the counts are not below the table")
                val content = card.closest(".hexana-tab-content") as HTMLElement
                assertTrue(card.rect().right <= content.rect().right, "the counts are cut off")
            }
        }
    }

    @Test
    fun countsStayBesideTheTableInAWidePanel(): Promise<Unit> = GlobalScope.promise {
        withSections(PartialComponentSamples.IMPORTS, onRight = false) { table, card ->
            assertTrue(card.rect().left >= table.rect().right, "the counts are not beside the table")
        }
    }

    private suspend fun withSections(bytes: ByteArray, onRight: Boolean, block: suspend (table: HTMLElement, card: HTMLElement) -> Unit) {
        val provider = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())
        withEditor(
            content = {
                CompositionLocalProvider(
                    LocalHost provides LayoutTestHost(),
                    LocalTabsPanelDock provides TabsPanelDock(onRight) {},
                ) {
                    BinaryEditorContent(fileName = "sample.wasm", provider = provider, initialActiveTab = "Sections")
                }
            },
        ) { root ->
            val card = awaitElement(root, "the counts") {
                elements(root, "h4").firstOrNull { it.textContent == "Summary" }?.parentElement as? HTMLElement
            }
            val table = awaitElement(root, "the sections table") {
                card.parentElement?.querySelector("table.hexana-panel-table") as? HTMLElement
            }
            delay(50)
            block(table, card)
        }
    }
}

private suspend fun afterFrame() = kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
    window.requestAnimationFrame { cont.resumeWith(Result.success(Unit)) }
}

/** Rows of the shown table that intersect its scrolling viewport. */
private fun visibleRows(root: HTMLElement): List<HTMLElement> {
    val scroller = (root.querySelector("table.hexana-panel-table") as? HTMLElement)?.parentElement as? HTMLElement ?: return emptyList()
    val view = scroller.rect()
    return elements(scroller, "tbody tr").filter { row ->
        val r = row.rect()
        r.height > 0 && r.bottom > view.top + 25 && r.top < view.bottom && row.textContent.orEmpty().contains("row ")
    }
}

private fun tableScroller(root: HTMLElement): HTMLElement =
    (root.querySelector("table.hexana-panel-table") as HTMLElement).parentElement as HTMLElement

private const val MIN_READABLE_COLUMN_PX = 40.0

private suspend fun withDockedEditor(block: suspend (HTMLElement) -> Unit) {
    withEditor(
        content = { provider ->
            val extraTabs = computeExtraTabs(provider.bytes.duplicate().position(0), provider)
            CompositionLocalProvider(
                LocalHost provides LayoutTestHost(),
                LocalTabsPanelDock provides TabsPanelDock(onRight = true) {},
            ) {
                BinaryEditorContent(fileName = "sample-clr.exe", provider = provider, extraTabs = extraTabs)
            }
        },
        block = block,
    )
}

private suspend fun withEditor(
    content: @androidx.compose.runtime.Composable (org.jetbrains.hexana.providers.BinaryProvider) -> Unit,
    block: suspend (HTMLElement) -> Unit,
) {
    val css = window.fetch("/kotlin/layout-fixtures/editor.css", js("({})").unsafeCast<RequestInit>()).await().text().await()
    val style = (document.createElement("style") as HTMLStyleElement).also {
        it.textContent = css
        document.head!!.appendChild(it)
    }
    val response: Response = window.fetch("/kotlin/layout-fixtures/sample-clr.exe", js("({})").unsafeCast<RequestInit>()).await()
    val bytes = Int8Array(response.arrayBuffer().await()).let { array ->
        ByteArray(array.length) { i -> array.asDynamic()[i] as Byte }
    }
    val provider = nativeOrGenericBinaryProvider(bytes.toCommonByteBuffer())
    val root = document.createElement("div").unsafeCast<HTMLDivElement>().also {
        it.id = "docked-tabs-test-root-${dockedDomRootSequence++}"
        it.style.width = "1000px"
        it.style.height = "600px"
        it.style.display = "flex"
        it.style.flexDirection = "column"
    }
    document.body!!.appendChild(root)
    var composition: Composition? = null
    try {
        composition = renderComposable(rootElementId = root.id) { content(provider) }
        block(root)
    } finally {
        composition?.dispose()
        root.parentNode?.removeChild(root)
        style.parentNode?.removeChild(style)
    }
}

private fun HTMLElement.rect() = getBoundingClientRect()

private fun verticalTab(root: HTMLElement, label: String): HTMLElement? =
    elements(root, ".hexana-vertical-tab").firstOrNull { it.textContent.orEmpty().startsWith(label) }

private fun elements(root: HTMLElement, selector: String): List<HTMLElement> {
    val nodes = root.querySelectorAll(selector)
    return (0 until nodes.length).mapNotNull { nodes.item(it) as? HTMLElement }
}

private suspend fun <T : Any> awaitElement(root: HTMLElement, what: String, find: () -> T?): T {
    repeat(200) {
        find()?.let { return it }
        delay(20)
    }
    error("timed out waiting for $what in: ${root.textContent.orEmpty().take(400)}")
}

private suspend fun awaitList(root: HTMLElement, what: String, find: () -> List<HTMLElement>): List<HTMLElement> =
    awaitElement(root, what) { find().takeIf { it.isNotEmpty() } }.also { delay(50) }

private class LayoutTestHost : Host {
    override fun showWat(watText: String, warning: String?) = Unit
    override fun runExport(exportName: String, invokeArgs: String, programArgs: String, isComponent: Boolean, wasmBytes: ByteArray?, runtime: String?, action: String?) = Unit
    override fun tabSelected(tabName: String) = Unit
    override fun updateRuntimeSetting(runtime: String) = Unit
    override fun navigateToParent() = Unit
    override fun saveAs() = Unit
    override fun openZipEntry(name: String, dataOffset: Long, compressedSize: Long, uncompressedSize: Long, compressionMethod: Int) = Unit
    override fun openTarEntry(name: String, dataOffset: Long, size: Long) = Unit
    override fun overwriteFile(bytes: ByteArray) = Unit
    override fun saveCopy(outputName: String, bytes: ByteArray) = Unit
    override fun openUrl(url: String) = Unit
    override fun openModule(moduleIndex: Int, fileName: String, data: ByteArray) = Unit
    override fun openDts(raw: Boolean) = Unit
    override fun openHttpBody(fileName: String, bodyBytes: ByteArray, httpContentType: String?, httpContentEncoding: String?) = Unit
    override fun openTextFile(fileName: String, content: String) = Unit
    override fun pickScriptFile() = Unit
    override fun createScriptFromTemplate(fileName: String, template: String?, jsConfigContent: String?) = Unit
    override fun openScriptForEditing(scriptPath: String, jsConfigContent: String?) = Unit
    override fun readScriptFile(scriptPath: String) = Unit
    override fun scriptTabAdded(scriptPath: String) = Unit
    override fun scriptTabRemoved(scriptPath: String) = Unit
    override fun ready() = Unit
}
