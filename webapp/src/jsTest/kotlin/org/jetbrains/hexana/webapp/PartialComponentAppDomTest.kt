package org.jetbrains.hexana.webapp

import androidx.compose.runtime.Composition
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import org.jetbrains.compose.web.renderComposable
import org.khronos.webgl.Uint8Array
import org.w3c.dom.CanvasRenderingContext2D
import org.w3c.dom.Element
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import org.w3c.fetch.RequestInit
import org.w3c.files.File
import kotlin.js.Promise
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

private const val NESTED_LABEL = "exports incomplete"
private const val SOME_IMPORTS = "Some imports could not be read. See the Problems tab."
private const val SOME_EXPORTS = "Some exports could not be read. See the Problems tab."
private const val NO_IMPORTS = "No imports could be read. See the Problems tab."
private const val NO_NUMBER = "Some nested components have no known number, so their edges are not shown. See the Problems tab."

/** WCAG AA for normal text. */
private const val TEXT_CONTRAST = 4.5

/**
 * Enough to tell drawn text from an empty node. The second line of every graph node is small and pale: about 2.9
 * at the default zoom.
 */
private const val DRAWN_CONTRAST = 2.0

/**
 * The whole web app, with its own styles, theme and parser worker, on a component whose import or export list is
 * not complete.
 */
@OptIn(DelicateCoroutinesApi::class)
class PartialComponentAppDomTest {

    @Test
    fun graphLabelIsDrawnInFullAndDoubleClickOpensTheNestedComponent(): Promise<Unit> = GlobalScope.promise {
        withApp(PartialComponentSamples.NESTED) { root, drawn ->
            openTab(root, "Dependencies")
            val label = await(root, "the drawn label") { drawn.lastOrNull { it.text == NESTED_LABEL && it.canvas.isConnected } }
            val canvas = label.canvas.getBoundingClientRect()
            assertTrue(label.left >= canvas.left && label.right <= canvas.right, "the label leaves the graph: $label")
            assertTrue(label.top >= canvas.top && label.bottom <= canvas.bottom, "the label leaves the graph: $label")
            val contrast = label.pixelContrast()
            assertTrue(contrast >= DRAWN_CONTRAST, "the label is not visible, its contrast is $contrast")

            val center = MouseEventInit(
                bubbles = true,
                cancelable = true,
                clientX = ((label.left + label.right) / 2).toInt(),
                clientY = ((label.top + label.bottom) / 2).toInt(),
            )
            for (type in listOf("mousedown", "mouseup", "click", "mousedown", "mouseup", "click", "dblclick")) {
                label.canvas.dispatchEvent(MouseEvent(type, center))
            }

            openTab(root, "Problems")
            await(root, "the problem of the nested component") { shown(root, "export entry could not be decoded at offset 17") }
            openTab(root, "Exports")
            assertReadable(await(root, "the text of the nested exports") { shown(root, SOME_EXPORTS) })
        }
    }

    @Test
    fun textsAndCountAreReadableInTheThemeOfTheApp(): Promise<Unit> = GlobalScope.promise {
        withApp(PartialComponentSamples.IMPORTS) { root, _ ->
            openTab(root, "Sections")
            assertReadable(await(root, "the count") { shown(root, "1 (incomplete)") })
            openTab(root, "Imports")
            assertReadable(await(root, "the text above the imports") { shown(root, SOME_IMPORTS) })
            openTab(root, "Dependencies")
            assertReadable(await(root, "the text above the graph") { shown(root, SOME_IMPORTS) })
        }
    }

    @Test
    fun linesAboveTheGraphAfterBrokenImport(): Promise<Unit> = GlobalScope.promise {
        withApp(PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN) { root, _ ->
            openTab(root, "Dependencies")
            assertReadable(await(root, "the line about the numbers") { shown(root, NO_NUMBER) })
            val text = root.textContent.orEmpty()
            assertTrue(NO_IMPORTS in text, "the line about the imports is missing")
            assertTrue(text.indexOf(NO_IMPORTS) < text.indexOf(NO_NUMBER), "the line about the numbers is not the last one")
        }
    }

    @Test
    fun lineAboveTheGraphAfterBrokenAlias(): Promise<Unit> = GlobalScope.promise {
        withApp(PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS) { root, _ ->
            openTab(root, "Dependencies")
            await(root, "the line about the numbers") { shown(root, NO_NUMBER) }
            val text = root.textContent.orEmpty()
            assertTrue("No imports could be read" !in text && "Some imports could not be read" !in text, "all imports are readable")
        }
    }

    @Test
    fun noLineAboveTheGraphOfReadableComponent(): Promise<Unit> = GlobalScope.promise {
        withApp(PartialComponentSamples.COMPONENT_IMPORT_READABLE) { root, drawn ->
            openTab(root, "Dependencies")
            await(root, "the drawn graph") { drawn.lastOrNull { it.text == "component 1" && it.canvas.isConnected } }
            assertTrue("See the Problems tab." !in root.textContent.orEmpty())
        }
    }

    private suspend fun withApp(bytes: ByteArray, block: suspend (root: HTMLElement, drawn: List<DrawnText>) -> Unit) {
        val added = mutableListOf<Element>()
        fun add(tag: String, parent: Element, init: HTMLElement.() -> Unit): HTMLElement =
            document.createElement(tag).unsafeCast<HTMLElement>().also {
                it.init()
                parent.appendChild(it)
                added += it
            }
        val drawn = mutableListOf<DrawnText>()
        var stopRecording: () -> Unit = {}
        var composition: Composition? = null
        try {
            for (name in listOf("theme.css", "editor.css")) {
                val response = window.fetch("/kotlin/layout-fixtures/$name", js("({})").unsafeCast<RequestInit>()).await()
                check(response.ok) { "$name is not served" }
                val css = response.text().await()
                add("style", document.head!!) { textContent = css }
            }
            add("script", document.body!!) {
                id = "hexana-release-info"
                setAttribute("type", "application/json")
                textContent = "__HEXANA_RELEASE_INFO__"
            }
            val root = add("div", document.body!!) {
                id = "partial-component-app-root"
                style.width = "1200px"
                style.height = "800px"
            }
            stopRecording = recordFillText { ctx, text, x, y -> drawn += drawnText(ctx, text, x, y) }
            composition = renderComposable(rootElementId = root.id) {
                WebAppRoot(telemetryFactory = WebAppTelemetryFactory { NoTelemetry })
            }
            drop(await(root, "the drop zone") { root.querySelector("[data-file-drop-zone]") }, bytes)
            block(root, drawn)
        } finally {
            stopRecording()
            composition?.dispose()
            added.forEach { it.remove() }
        }
    }

    private fun drop(target: Element, bytes: ByteArray) {
        val data = Uint8Array(bytes.toTypedArray())
        val file = js("new File([data], 'component.wasm')").unsafeCast<File>()
        val event = js("new Event('drop', { bubbles: true, cancelable: true })")
        event.dataTransfer = js("({ files: { item: function (index) { return index === 0 ? file : null; } } })")
        target.dispatchEvent(event.unsafeCast<Event>())
    }

    private suspend fun openTab(root: HTMLElement, name: String) {
        await(root, "the $name tab") {
            elements(root, ".hexana-tab").firstOrNull { it.textContent.orEmpty().trim().startsWith(name) }
        }.click()
    }

    /** The innermost visible element that contains [text]. */
    private fun shown(root: HTMLElement, text: String): HTMLElement? =
        elements(root, "*").lastOrNull { text in it.textContent.orEmpty() && it.getBoundingClientRect().height > 0 }

    private fun elements(root: HTMLElement, selector: String): List<HTMLElement> {
        val nodes = root.querySelectorAll(selector)
        return List(nodes.length) { nodes.item(it).unsafeCast<HTMLElement>() }
    }

    private fun assertReadable(element: HTMLElement) {
        val color = rgba(window.getComputedStyle(element).color)
        val background = generateSequence<Element>(element) { it.parentElement }
            .map { rgba(window.getComputedStyle(it).backgroundColor) }
            .firstOrNull { it.getOrElse(3) { 1.0 } == 1.0 }
        val contrast = contrast(luminance(color), luminance(checkNotNull(background) { "no background" }))
        assertTrue(contrast >= TEXT_CONTRAST, "'${element.textContent}' has a contrast of $contrast")
    }

    private fun rgba(color: String): List<Double> =
        color.substringAfter('(').substringBefore(')').split(',').map { it.trim().toDouble() }

    private suspend fun <T : Any> await(root: HTMLElement, what: String, find: () -> T?): T {
        repeat(500) {
            find()?.let { return it }
            delay(20)
        }
        error("timed out waiting for $what in: ${root.textContent.orEmpty().take(600)}")
    }
}

/** A text on [canvas] and the place it takes in the window. */
private class DrawnText(
    val text: String,
    val canvas: HTMLCanvasElement,
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    override fun toString(): String = "$left..$right x $top..$bottom"
}

/** Reports every text drawn on a canvas to [record] until the returned function is called. */
private fun recordFillText(record: (CanvasRenderingContext2D, String, Double, Double) -> Unit): () -> Unit {
    val prototype = js("CanvasRenderingContext2D.prototype")
    val original = prototype.fillText
    prototype.fillText = js("(function (text, x, y) { record(this, text, x, y); return original.apply(this, arguments); })")
    return { prototype.fillText = original }
}

private fun drawnText(ctx: CanvasRenderingContext2D, text: String, x: Double, y: Double): DrawnText {
    val metrics = ctx.measureText(text).asDynamic()
    val transform = ctx.asDynamic().getTransform()
    val rect = ctx.canvas.getBoundingClientRect()
    val pixel = rect.width / ctx.canvas.width
    fun windowX(value: Double) = rect.left + (value * (transform.a as Double) + (transform.e as Double)) * pixel
    fun windowY(value: Double) = rect.top + (value * (transform.d as Double) + (transform.f as Double)) * pixel
    return DrawnText(
        text,
        ctx.canvas,
        left = windowX(x - (metrics.actualBoundingBoxLeft as Double)),
        top = windowY(y - (metrics.actualBoundingBoxAscent as Double)),
        right = windowX(x + (metrics.actualBoundingBoxRight as Double)),
        bottom = windowY(y + (metrics.actualBoundingBoxDescent as Double)),
    )
}

/** The contrast between the brightest and the darkest pixel in the place of the text. */
private fun DrawnText.pixelContrast(): Double {
    val rect = canvas.getBoundingClientRect()
    val pixel = canvas.width / rect.width
    val image = canvas.getContext("2d").unsafeCast<CanvasRenderingContext2D>().getImageData(
        (left - rect.left) * pixel,
        (top - rect.top) * pixel,
        (right - left) * pixel,
        (bottom - top) * pixel,
    ).data
    var darkest = 1.0
    var brightest = 0.0
    for (i in 0 until image.length step 4) {
        val value = luminance(List(3) { image.asDynamic()[i + it].unsafeCast<Int>().toDouble() })
        darkest = min(darkest, value)
        brightest = max(brightest, value)
    }
    return contrast(darkest, brightest)
}

/** Relative luminance of an sRGB colour with channels from 0 to 255, as WCAG defines it. */
private fun luminance(color: List<Double>): Double {
    val (r, g, b) = color.take(3).map { channel ->
        val value = channel / 255
        if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

private fun contrast(a: Double, b: Double): Double = (max(a, b) + 0.05) / (min(a, b) + 0.05)

private object NoTelemetry : WebAppTelemetry {
    override val isEnabled: Boolean = false
    override fun initialize() = Unit
    override fun setEnabled(enabled: Boolean) = Unit
    override fun captureBinaryOpened(fileSizeBytes: Int, parserFormat: String?) = Unit
    override fun captureTabSelected(tabName: String) = Unit
}
