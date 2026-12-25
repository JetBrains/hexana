package org.jetbrains.hexana.vscode

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.renderComposable
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val ROW_RUN = "[title=\"Run 'wasi:cli/run@0.2.0'\"]"
private const val ANY_ROW_RUN = ".hexana-row-action-run"
private const val TOOLBAR_RUN = "[title='Run Wasm module']"
private const val TOOLBAR_DEBUG = "[title='Debug Wasm module']"
private const val DIALOG = ".hexana-dialog"
private const val DIALOG_RUN = ".hexana-dialog-btn-ok"

/** From the Run control of a component to the message that the extension host gets. */
class RunExportDialogTest {
    private val header = "00 61 73 6d 0d 00 01 00 "

    /** Function type 0 and the function import `f`. */
    private val functionImport = "07 05 01 40 00 01 00 0a 06 01 00 01 66 01 00 "

    /** The instance export `wasi:cli/run@0.2.0`, without the section header. */
    private val runExport = "00 12 77 61 73 69 3a 63 6c 69 2f 72 75 6e 40 30 2e 32 2e 30 05 00 00 "

    /** Exports `wasi:cli/run@0.2.0` and the function `g`. */
    private val readableExports = "0b 1e 02 " + runExport + "00 01 67 01 00 00"

    /** C: import `f`, all exports readable. */
    private val readable = header + functionImport + readableExports

    /** Y: import `f`; the export after `wasi:cli/run@0.2.0` cannot be decoded. */
    private val brokenExport = header + functionImport + "0b 20 02 " + runExport + "00 01 65 05 00 01 02 40"

    /** R: the only import cannot be decoded. */
    private val brokenImport = header + "0a 06 01 00 01 61 02 40 " + readableExports

    @Test
    fun rowOfReadableComponentSendsOneRunMessage(): Promise<Unit> = assertRunIsSent({ ExportsPanel(readable) }, ROW_RUN)

    @Test
    fun rowNextToBrokenExportSendsOneRunMessage(): Promise<Unit> = assertRunIsSent({ ExportsPanel(brokenExport) }, ROW_RUN)

    @Test
    fun toolbarOfReadableComponentSendsOneRunMessage(): Promise<Unit> = assertRunIsSent({ Toolbar(readable) }, TOOLBAR_RUN)

    @Test
    fun toolbarNextToBrokenExportSendsOneRunMessage(): Promise<Unit> = assertRunIsSent({ Toolbar(brokenExport) }, TOOLBAR_RUN)

    @Test
    fun rowsNextToBrokenImportHaveNoRunControl(): Promise<Unit> = rendered(
        { ExportsPanel(brokenImport) },
        { root ->
            // The table is there, so a missing control is not just a missing tab.
            assertEquals(true, "wasi:cli/run@0.2.0" in root.textContent.orEmpty(), "Exports table is not shown")
            assertNull(root.querySelector(ANY_ROW_RUN), "Run control in a row")
            assertEquals(0, runMessages().size)
        },
    )

    @Test
    fun toolbarNextToBrokenImportHasNoRunControl(): Promise<Unit> = rendered(
        { Toolbar(brokenImport) },
        { root ->
            assertEquals(true, "component.wasm" in root.textContent.orEmpty(), "toolbar is not shown")
            assertNull(root.querySelector(TOOLBAR_RUN), "Run button")
            assertNull(root.querySelector(TOOLBAR_DEBUG), "Debug button")
            assertEquals(0, runMessages().size)
        },
    )

    private fun assertRunIsSent(content: @Composable () -> Unit, runControl: String): Promise<Unit> = rendered(
        content,
        { root -> root.click(runControl) },
        { root ->
            assertNotNull(root.querySelector(DIALOG), "dialog")
            assertEquals(0, runMessages().size, "nothing is sent before the dialog is confirmed")
            root.click(DIALOG_RUN)
        },
        { root ->
            val message = runMessages().single()
            assertEquals(true, message.isComponent as Boolean)
            assertEquals(listOf("f"), message.componentImports.unsafeCast<Array<String>>().toList())
            assertNull(root.querySelector(DIALOG), "dialog after Run")
        },
    )

    @Composable
    private fun ExportsPanel(hex: String) {
        HexanaPanel(provider(hex), HexSelectionState(), fileName = "component.wasm", activeTab = "Exports")
    }

    @Composable
    private fun Toolbar(hex: String) {
        val provider = provider(hex)
        EditorToolbar(fileName = "component.wasm", size = provider.bytes.toByteArray().size, provider = provider)
    }

    private val providers = mutableMapOf<String, WasmComponentBinaryProvider>()

    /** The same provider for every recomposition of a test. */
    private fun provider(hex: String): WasmComponentBinaryProvider = providers.getOrPut(hex) {
        WasmComponentBinaryProvider(hex.split(' ').map { it.toInt(16).toByte() }.toByteArray().toCommonByteBuffer())
    }

    private fun HTMLElement.click(selector: String) =
        assertNotNull(querySelector(selector), "no element $selector").unsafeCast<HTMLElement>().click()

    /** Renders [content] with the real VS Code host and runs [steps], waiting until the page is drawn before each one. */
    private fun rendered(content: @Composable () -> Unit, vararg steps: (HTMLElement) -> Unit): Promise<Unit> =
        Promise { resolve, reject ->
            installMessageRecorder()
            val root = document.createElement("div").unsafeCast<HTMLElement>()
            root.id = "run-export-dialog-root"
            root.style.width = "800px"
            root.style.height = "600px"
            var composition: Composition? = null
            fun finish(failure: Throwable?) {
                composition?.dispose()
                root.remove()
                if (failure == null) resolve(Unit) else reject(failure)
            }
            fun runFrom(index: Int) {
                if (index == steps.size) return finish(null)
                window.requestAnimationFrame {
                    window.requestAnimationFrame {
                        val failure = runCatching { steps[index](root) }.exceptionOrNull()
                        if (failure == null) runFrom(index + 1) else finish(failure)
                    }
                }
            }
            try {
                assertNull(document.getElementById(root.id), "a former test left its elements behind")
                document.body!!.appendChild(root)
                composition = renderComposable(rootElementId = root.id) {
                    CompositionLocalProvider(LocalHost provides VscodeHost()) { content() }
                }
                runFrom(0)
            } catch (failure: Throwable) {
                finish(failure)
            }
        }
}

private val sentMessages = mutableListOf<dynamic>()

private fun runMessages(): List<dynamic> = sentMessages.filter { it.type == "run-export" }

/** The bridge acquires the VS Code API once per page, so all tests share one recorder. */
private fun installMessageRecorder() {
    sentMessages.clear()
    val api = js("({})")
    api.postMessage = { message: dynamic -> sentMessages.add(message); Unit }
    window.asDynamic().acquireVsCodeApi = { api }
}
