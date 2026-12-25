package org.jetbrains.hexana.vscode

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.renderComposable
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.WasmComponentTableTabsProvider
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SOME_IMPORTS = "Some imports could not be read. See the Problems tab."
private const val NO_IMPORTS = "No imports could be read. See the Problems tab."
private const val SOME_EXPORTS = "Some exports could not be read. See the Problems tab."

/** What VS Code shows of a component whose import or export section has an entry that cannot be decoded. */
class ComponentPartialListsTest {

    // Exports table

    @Test
    fun enrichedExportsKeepRowsAndText() {
        val exports = enrichedExports(PartialComponentSamples.EXPORTS)
        assertEquals(listOf("d"), exports.names())
        assertEquals(SOME_EXPORTS, exports.prologueText)
    }

    @Test
    fun nothingIsRunnableNextToBrokenImport() {
        val requests = mutableListOf<String>()
        val exports = enrichedExports(PartialComponentSamples.RUN_WITH_BROKEN_IMPORT, requests)
        assertEquals(listOf("wasi:cli/run@0.2.0", "g"), exports.names())
        assertEquals(listOf(false, false), exports.runnableRows())

        exports.runAllRows()
        assertEquals(emptyList(), requests, "a row that cannot run must not open a dialog or start a run")
    }

    @Test
    fun exportsOfReadableComponentAreRunnable() {
        val requests = mutableListOf<String>()
        val exports = enrichedExports(PartialComponentSamples.RUN_READABLE, requests)
        assertEquals(listOf(true, true), exports.runnableRows())

        exports.runAllRows()
        assertEquals(listOf("program dialog wasi:cli/run@0.2.0", "function dialog g"), requests)
    }

    @Test
    fun wasiCliRunIsRunnableNextToBrokenExport() {
        for (bytes in listOf(PartialComponentSamples.RUN_WITH_BROKEN_EXPORT, PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT)) {
            val requests = mutableListOf<String>()
            val exports = enrichedExports(bytes, requests)
            assertEquals(listOf(true), exports.runnableRows())

            exports.runAllRows()
            assertEquals(listOf("program dialog wasi:cli/run@0.2.0"), requests)
        }
    }

    @Test
    fun instanceOfBrokenNestedComponentIsNotRunnable() {
        val exports = enrichedExports(PartialComponentSamples.NESTED)
        assertEquals(listOf("f2", "i2"), exports.names())
        assertEquals(listOf(true, false), exports.runnableRows())
    }

    // Dependency graph

    @Test
    fun graphShowsReadableEntries() {
        assertGraph(PartialComponentSamples.IMPORTS, imports = listOf("a"), exports = listOf("a2", "b2", "c2"))
        assertGraph(PartialComponentSamples.EXPORTS, imports = emptyList(), exports = listOf("d"))
        assertGraph(PartialComponentSamples.NO_IMPORT_READABLE, imports = emptyList(), exports = emptyList())
        assertGraph(PartialComponentSamples.SOUND, imports = listOf("a", "b"), exports = listOf("a2", "b2", "c2"))
    }

    @Test
    fun graphLabelsNestedComponentWithBrokenExport() {
        val nodes = buildDependencyGraph(provider(PartialComponentSamples.NESTED)).nodes.values
        assertEquals("exports incomplete", nodes.single { it.kind == NodeKind.NESTED_COMPONENT }.sublabel)
    }

    @Test
    fun graphNotes() {
        assertEquals(listOf(SOME_IMPORTS), buildDependencyGraph(provider(PartialComponentSamples.IMPORTS)).notes)
        assertEquals(listOf(SOME_EXPORTS), buildDependencyGraph(provider(PartialComponentSamples.EXPORTS)).notes)
        assertEquals(listOf(NO_IMPORTS), buildDependencyGraph(provider(PartialComponentSamples.NO_IMPORT_READABLE)).notes)
        assertEquals(emptyList(), buildDependencyGraph(provider(PartialComponentSamples.NESTED)).notes)
        assertEquals(emptyList(), buildDependencyGraph(provider(PartialComponentSamples.SOUND)).notes)
    }

    /** The legend lies over the graph, so the text must not share an element with it. */
    @Test
    fun incompleteTextStandsOutsideTheGraphAndItsLegend(): Promise<Unit> =
        rendered({ DependencyGraphTabContent(provider(PartialComponentSamples.IMPORTS)) }) { root ->
            assertTrue(SOME_IMPORTS in root.textContent.orEmpty())
            var graph = assertNotNull(root.querySelector("canvas"), "canvas").parentElement
            while (graph != null && "Legend" !in graph.textContent.orEmpty()) graph = graph.parentElement
            assertTrue(SOME_IMPORTS !in assertNotNull(graph, "element with canvas and legend").textContent.orEmpty())
        }

    @Test
    fun emptyGraphShowsWhyNothingIsThere(): Promise<Unit> =
        rendered({ DependencyGraphTabContent(provider(PartialComponentSamples.NO_IMPORT_READABLE)) }) { root ->
            assertTrue(NO_IMPORTS in root.textContent.orEmpty())
            assertTrue("No dependency graph available for this component." in root.textContent.orEmpty())
        }

    @Test
    fun graphOfReadableComponentHasNoText(): Promise<Unit> =
        rendered({ DependencyGraphTabContent(provider(PartialComponentSamples.SOUND)) }) { root ->
            assertNotNull(root.querySelector("canvas"))
            assertTrue("See the Problems tab." !in root.textContent.orEmpty())
        }

    // Summary

    @Test
    fun summaryMarksIncompleteImportCount(): Promise<Unit> =
        renderedSummary(PartialComponentSamples.IMPORTS) { lines ->
            assertEquals("Imports: 1 (incomplete)", lines.single { it.startsWith("Imports:") })
            assertEquals("Exports: 3", lines.single { it.startsWith("Exports:") })
        }

    @Test
    fun summaryMarksImportCountWithoutReadableEntry(): Promise<Unit> =
        renderedSummary(PartialComponentSamples.NO_IMPORT_READABLE) { lines ->
            assertEquals("Imports: 0 (incomplete)", lines.single { it.startsWith("Imports:") })
        }

    @Test
    fun summaryOfReadableComponentHasPlainCounts(): Promise<Unit> =
        renderedSummary(PartialComponentSamples.SOUND) { lines ->
            assertEquals("Imports: 2", lines.single { it.startsWith("Imports:") })
            assertEquals("Exports: 3", lines.single { it.startsWith("Exports:") })
        }

    // Whole panel

    @Test
    fun panelOfComponentWithBrokenImportHasAllTabs(): Promise<Unit> =
        rendered({
            HexanaPanel(provider(PartialComponentSamples.IMPORTS), HexSelectionState(), fileName = "component.wasm")
        }) { root ->
            val tabs = elements(root, ".hexana-tab").map { it.textContent.orEmpty() }
            for (name in listOf("Sections", "Imports", "Exports", "Modules", "Components", "Dependencies", "Problems")) {
                assertTrue(tabs.any { it.startsWith(name) }, "$name is missing in $tabs")
            }
        }

    private fun provider(bytes: ByteArray) = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())

    /** The Exports tab of [bytes]; dialogs and runs that its row actions ask for are added to [requests]. */
    private fun enrichedExports(bytes: ByteArray, requests: MutableList<String> = mutableListOf()): TableTabDescriptor {
        val provider = provider(bytes)
        return WasmComponentTableTabsProvider().tableTabs(provider)
            .enrichComponentTabs(
                provider,
                "component.wasm",
                TestHost(onRunExport = { requests += "run $it" }),
                onPendingProgramArgs = { requests += "program dialog ${it.exportName}" },
                onPendingComponentArgs = { invokeName, _, _ -> requests += "function dialog $invokeName" },
            )
            .single { it.name == "Exports" }
    }

    private fun TableTabDescriptor.runAllRows() {
        val action = assertNotNull(rowAction, "$name has no row action")
        repeat(rowCount) { action.action(it) }
    }

    private fun TableTabDescriptor.names(): List<String> {
        val cell = columns.single { it.name == "Name" }.cellProvider
        return List(rowCount) { cell(it).representation }
    }

    private fun TableTabDescriptor.runnableRows(): List<Boolean> {
        val action = assertNotNull(rowAction, "$name has no row action")
        return List(rowCount) { action.tooltipProvider(it) != null }
    }

    private fun assertGraph(bytes: ByteArray, imports: List<String>, exports: List<String>) {
        val nodes = buildDependencyGraph(provider(bytes)).nodes.values
        assertEquals(imports, nodes.filter { it.kind == NodeKind.IMPORT }.map { it.label })
        assertEquals(exports, nodes.filter { it.kind == NodeKind.EXPORT }.map { it.label })
    }

    private fun renderedSummary(bytes: ByteArray, assertion: (List<String>) -> Unit): Promise<Unit> =
        rendered({ SummaryTabContent(provider(bytes), HexSelectionState()) }) { root ->
            assertion(elements(root, "div").filter { it.childElementCount == 0 }.map { it.textContent.orEmpty() })
        }

    private fun elements(root: HTMLElement, selector: String): List<HTMLElement> {
        val nodes = root.querySelectorAll(selector)
        return List(nodes.length) { nodes.item(it).unsafeCast<HTMLElement>() }
    }

    /** Renders [content] into the page, waits until it is drawn, runs [assertion], and cleans up. */
    private fun rendered(content: @Composable () -> Unit, assertion: (HTMLElement) -> Unit): Promise<Unit> =
        Promise { resolve, reject ->
            val root = document.createElement("div").unsafeCast<HTMLElement>()
            root.id = "component-partial-lists-root"
            root.style.width = "800px"
            root.style.height = "600px"
            var composition: Composition? = null
            fun finish(failure: Throwable?) {
                composition?.dispose()
                root.remove()
                if (failure == null) resolve(Unit) else reject(failure)
            }
            try {
                assertNull(document.getElementById(root.id), "a former test left its elements behind")
                document.body!!.appendChild(root)
                composition = renderComposable(rootElementId = root.id) {
                    CompositionLocalProvider(LocalHost provides TestHost()) { content() }
                }
                window.requestAnimationFrame {
                    window.requestAnimationFrame { finish(runCatching { assertion(root) }.exceptionOrNull()) }
                }
            } catch (failure: Throwable) {
                finish(failure)
            }
        }
}

private class TestHost(private val onRunExport: (String) -> Unit = {}) : Host {
    override val canRunExport: Boolean = true
    override fun showWat(watText: String, warning: String?) = Unit
    override fun runExport(
        exportName: String,
        invokeArgs: String,
        programArgs: String,
        isComponent: Boolean,
        wasmBytes: ByteArray?,
        runtime: String?,
        action: String?,
    ) = onRunExport(exportName)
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
