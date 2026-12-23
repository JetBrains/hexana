package org.jetbrains.hexana.webapp

import androidx.compose.runtime.Composition
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import org.jetbrains.compose.web.renderComposable
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.ColumnWidth
import org.jetbrains.hexana.shared.PrologueActionDescriptor
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.vscode.HexSelectionState
import org.jetbrains.hexana.vscode.TableTabContent
import org.w3c.dom.DOMRect
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLStyleElement
import org.w3c.dom.Node
import org.w3c.fetch.RequestInit
import kotlin.js.Promise
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private var prologueDomRootSequence = 0

private const val MAX_PROLOGUE_HEIGHT_PX = 160.0

/**
 * The text above a table, laid out by the browser with the real `editor.css`. Text with several
 * lines gets a height-limited block that scrolls and is reachable from the keyboard; text with one
 * line keeps the links inline after it.
 */
@OptIn(DelicateCoroutinesApi::class)
class PrologueLayoutDomTest {

    @Test
    fun shortMultiLineTextPutsEachLineOnItsOwnRowAndTheLinksBelow(): Promise<Unit> = GlobalScope.promise {
        val lines = prologueLines(3)
        withPrologue(mutableStateOf(lines.joinToString("\n"))) { root ->
            val tops = lines.map { textRect(root, it).top }
            assertEquals(tops.distinct().sorted(), tops, "lines do not start on their own rows: $tops")

            val block = textBlock(root, lines)
            links(root).forEach { link ->
                assertTrue(
                    link.getBoundingClientRect().top >= block.getBoundingClientRect().bottom - 1,
                    "link '${link.textContent}' is not below the text",
                )
            }
            assertNoTabStop(root, block)
            assertTrue(block.scrollHeight <= block.clientHeight, "three lines must not scroll")
        }
    }

    @Test
    fun longTextScrollsWithinTheHeightLimitAndIsATabStop(): Promise<Unit> = GlobalScope.promise {
        val lines = prologueLines(40)
        withPrologue(mutableStateOf(lines.joinToString("\n"))) { root ->
            val block = textBlock(root, lines)
            val height = block.getBoundingClientRect().height
            assertTrue(height <= MAX_PROLOGUE_HEIGHT_PX + 0.5, "the text block is ${height}px high")
            assertTrue(block.scrollHeight > block.clientHeight, "the text does not overflow its block")
            awaitThat("the overflowing text to become a tab stop") { block.getAttribute("tabindex") == "0" }

            links(root).forEach { link ->
                assertTrue(!block.contains(link), "link '${link.textContent}' scrolls away with the text")
                assertTrue(
                    link.getBoundingClientRect().top >= block.getBoundingClientRect().bottom - 1,
                    "link '${link.textContent}' is not below the text",
                )
            }

            block.scrollTop = block.scrollHeight.toDouble()
            assertTrue(
                textRect(root, lines.last()).bottom <= block.getBoundingClientRect().bottom + 1,
                "scrolling to the end does not reveal the last line",
            )
        }
    }

    @Test
    fun focusOutlineStaysClearOfTheTextAndDoesNotMoveIt(): Promise<Unit> = GlobalScope.promise {
        val lines = prologueLines(40)
        withPrologue(mutableStateOf(lines.joinToString("\n"))) { root ->
            val block = textBlock(root, lines)
            awaitThat("the overflowing text to become a tab stop") { block.getAttribute("tabindex") == "0" }
            val unfocused = textRect(root, lines.first())

            // Without preventScroll the test page scrolls, which moves every viewport coordinate.
            block.asDynamic().focus(js("({ preventScroll: true })"))
            val style = window.getComputedStyle(block)
            assertEquals("solid", style.outlineStyle, "the focused text block has no outline")
            val focused = textRect(root, lines.first())
            assertEquals(unfocused.left to unfocused.top, focused.left to focused.top, "focus moved the text")

            // A negative offset draws the outline that far inside the block.
            val reach = -style.asDynamic().outlineOffset.unsafeCast<String>().removeSuffix("px").toDouble()
            val box = block.getBoundingClientRect()
            val topGap = focused.top - box.top
            // Where a wrapped line may end: left of the scrollbar and the padding.
            val rightGap = box.width - block.clientWidth + style.paddingRight.removeSuffix("px").toDouble()
            block.scrollTop = block.scrollHeight.toDouble()
            val bottomGap = box.bottom - textRect(root, lines.last()).bottom
            val gaps = mapOf("left" to focused.left - box.left, "top" to topGap, "right" to rightGap, "bottom" to bottomGap)
            assertTrue(gaps.values.all { it > reach }, "the outline reaches ${reach}px into the block, gaps to the text: $gaps")
        }
    }

    /** The text changes in place when the targets or the catalog are refreshed. */
    @Test
    fun textThatStopsOverflowingIsNoLongerATabStop(): Promise<Unit> = GlobalScope.promise {
        val long = prologueLines(40)
        val short = prologueLines(3)
        val text = mutableStateOf(long.joinToString("\n"))
        withPrologue(text) { root ->
            awaitThat("the overflowing text to become a tab stop") {
                textBlock(root, long).getAttribute("tabindex") == "0"
            }
            text.value = short.joinToString("\n")
            awaitThat("the shorter text to stop being a tab stop") {
                !root.textContent.orEmpty().contains(long.last()) && !textBlock(root, short).hasAttribute("tabindex")
            }
        }
    }

    @Test
    fun singleLineTextKeepsTheLinksInline(): Promise<Unit> = GlobalScope.promise {
        val line = "Only one line."
        withPrologue(mutableStateOf(line)) { root ->
            val text = textRect(root, line)
            val first = links(root).first()
            val link = first.getBoundingClientRect()
            assertTrue(abs(link.top - text.top) < 3, "the first link moved off the text row: ${link.top} vs ${text.top}")
            assertTrue(link.left >= text.right, "the first link does not follow the text")

            val container = assertNotNull(first.parentElement as? HTMLElement)
            assertTrue(container.textContent.orEmpty().startsWith(line), "text and links no longer share one block")
            assertNoTabStop(root, container, except = links(root))
            assertTrue(window.getComputedStyle(container).overflowY == "visible", "a single line must not get a scroll block")
        }
    }

    /** Lines long enough to tell apart, short enough not to wrap in the 1000 px root. */
    private fun prologueLines(count: Int): List<String> = List(count) { "Runs on Runtime${it + 100} >= 1." }

    private fun links(root: HTMLElement): List<HTMLElement> =
        root.all("[role=link]").also { assertEquals(2, it.size, "expected both links") }

    /** The innermost element holding every one of [lines] and none of the links. */
    private fun textBlock(root: HTMLElement, lines: List<String>): HTMLElement {
        val block = root.all("*").lastOrNull { element ->
            val text = element.textContent.orEmpty()
            lines.all { it in text } && element.querySelector("[role=link]") == null
        }
        return assertNotNull(block, "the text has no block of its own, apart from the links")
    }

    private fun assertNoTabStop(root: HTMLElement, block: HTMLElement, except: List<HTMLElement> = emptyList()) {
        val stop = root.all("[tabindex]").firstOrNull { it !in except && (it.contains(block) || block.contains(it)) }
        assertNull(stop, "text that fits must not be a tab stop")
    }

    /** Where the browser put [text], which must lie within one DOM text node. */
    private fun textRect(root: HTMLElement, text: String): DOMRect {
        val node = assertNotNull(textNodeWith(root, text), "'$text' is not rendered")
        val start = node.nodeValue.orEmpty().indexOf(text)
        val range = document.createRange()
        range.setStart(node, start)
        range.setEnd(node, start + text.length)
        return range.asDynamic().getBoundingClientRect().unsafeCast<DOMRect>()
    }

    private fun textNodeWith(node: Node, text: String): Node? {
        if (node.nodeType == Node.TEXT_NODE) return node.takeIf { text in it.nodeValue.orEmpty() }
        for (i in 0 until node.childNodes.length) {
            textNodeWith(node.childNodes.item(i) ?: continue, text)?.let { return it }
        }
        return null
    }

    private fun HTMLElement.all(selector: String): List<HTMLElement> {
        val nodes = querySelectorAll(selector)
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? HTMLElement }
    }

    private suspend fun awaitThat(what: String, condition: () -> Boolean) {
        repeat(100) {
            if (condition()) return
            delay(20)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private suspend fun withPrologue(text: MutableState<String>, block: suspend (HTMLElement) -> Unit) {
        val css = window.fetch("/kotlin/layout-fixtures/editor.css", js("({})").unsafeCast<RequestInit>()).await().text().await()
        val style = (document.createElement("style") as HTMLStyleElement).also {
            it.textContent = css
            document.head!!.appendChild(it)
        }
        val root = document.createElement("div").unsafeCast<HTMLDivElement>().also {
            it.id = "prologue-test-root-${prologueDomRootSequence++}"
            it.style.width = "1000px"
            it.style.height = "600px"
            it.style.display = "flex"
            it.style.flexDirection = "column"
        }
        document.body!!.appendChild(root)
        var composition: Composition? = null
        try {
            val selection = HexSelectionState()
            composition = renderComposable(rootElementId = root.id) { TableTabContent(descriptor(text.value), selection) }
            awaitThat("the prologue links") { root.querySelector("[role=link]") != null }
            block(root)
        } finally {
            composition?.dispose()
            root.parentNode?.removeChild(root)
            style.parentNode?.removeChild(style)
        }
    }

    private fun descriptor(text: String) = TableTabDescriptor(
        name = "Prologue",
        columns = listOf(ColumnDescriptor("Name", ColumnWidth.Fill()) { i -> CellValue("row $i") }),
        rowCount = 3,
        prologueText = text,
        prologueActions = listOf(PrologueActionDescriptor("First link") {}, PrologueActionDescriptor("Second link") {}),
    )
}
