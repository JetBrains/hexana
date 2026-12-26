package org.jetbrains.hexana.ui

import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.WasmComponentTableTabsProvider
import org.jetbrains.hexana.ui.panel.DependencyGraph
import org.jetbrains.hexana.ui.panel.GraphEdge
import org.jetbrains.hexana.ui.panel.GraphNavigation
import org.jetbrains.hexana.ui.panel.NodeKind
import org.jetbrains.hexana.ui.panel.buildDependencyGraph
import org.jetbrains.hexana.ui.panel.enrichComponentTabs

/** What the IDE shows of a component whose import or export section has an entry that cannot be decoded. */
class ComponentPartialListsTest : BasePlatformTestCase() {

    private val someImports = "Some imports could not be read. See the Problems tab."
    private val noImports = "No imports could be read. See the Problems tab."
    private val someExports = "Some exports could not be read. See the Problems tab."
    private val noNumber = "Some nested components have no known number, so their edges are not shown. See the Problems tab."

    // Tables

    fun testEnrichedImportsKeepRowsAndText() {
        val imports = enrichedTab(PartialComponentSamples.IMPORTS, "Imports")
        assertEquals(listOf("a"), imports.names())
        assertEquals(someImports, imports.prologueText)

        val exports = enrichedTab(PartialComponentSamples.IMPORTS, "Exports")
        assertEquals(listOf("a2", "b2", "c2"), exports.names())
        assertNull(exports.prologueText)
    }

    fun testEnrichedImportsWithoutReadableEntryKeepText() {
        val imports = enrichedTab(PartialComponentSamples.NO_IMPORT_READABLE, "Imports")
        assertEquals(0, imports.rowCount)
        assertEquals(noImports, imports.emptyMessage)
    }

    fun testEnrichedExportsKeepRowsAndText() {
        val exports = enrichedTab(PartialComponentSamples.EXPORTS, "Exports")
        assertEquals(listOf("d"), exports.names())
        assertEquals(someExports, exports.prologueText)
    }

    fun testNothingIsRunnableNextToBrokenImport() {
        val exports = enrichedTab(PartialComponentSamples.RUN_WITH_BROKEN_IMPORT, "Exports")
        assertEquals(listOf("wasi:cli/run@0.2.0", "g"), exports.names())
        assertEquals(listOf(null, null), exports.runTooltips())
    }

    fun testExportsOfReadableComponentAreRunnable() {
        val exports = enrichedTab(PartialComponentSamples.RUN_READABLE, "Exports")
        assertEquals(listOf("Run 'wasi:cli/run@0.2.0'", "Run 'g'"), exports.runTooltips())
    }

    fun testWasiCliRunIsRunnableNextToBrokenExport() {
        for (bytes in listOf(PartialComponentSamples.RUN_WITH_BROKEN_EXPORT, PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT)) {
            assertEquals(listOf("Run 'wasi:cli/run@0.2.0'"), enrichedTab(bytes, "Exports").runTooltips())
        }
    }

    fun testInstanceOfBrokenNestedComponentIsNotRunnable() {
        val exports = enrichedTab(PartialComponentSamples.NESTED, "Exports")
        assertEquals(listOf("f2", "i2"), exports.names())
        assertEquals(listOf("Run 'f2'", null), exports.runTooltips())
    }

    // Dependency graph

    fun testGraphShowsReadableEntries() {
        assertGraph(PartialComponentSamples.IMPORTS, imports = listOf("a"), exports = listOf("a2", "b2", "c2"))
        assertGraph(PartialComponentSamples.EXPORTS, imports = emptyList(), exports = listOf("d"))
        assertGraph(PartialComponentSamples.SOUND, imports = listOf("a", "b"), exports = listOf("a2", "b2", "c2"))
    }

    fun testGraphWithoutReadableEntryIsEmpty() {
        assertEquals(emptyMap<String, Any>(), buildDependencyGraph(provider(PartialComponentSamples.NO_IMPORT_READABLE)).nodes)
    }

    fun testGraphLabelsNestedComponentWithBrokenExport() {
        val nodes = buildDependencyGraph(provider(PartialComponentSamples.NESTED)).nodes.values
        assertEquals("exports incomplete", nodes.single { it.kind == NodeKind.NESTED_COMPONENT }.sublabel)
    }

    fun testGraphNotes() {
        assertEquals(listOf(someImports, noNumber), buildDependencyGraph(provider(PartialComponentSamples.IMPORTS)).notes)
        assertEquals(listOf(someExports), buildDependencyGraph(provider(PartialComponentSamples.EXPORTS)).notes)
        assertEquals(listOf(noImports), buildDependencyGraph(provider(PartialComponentSamples.NO_IMPORT_READABLE)).notes)
        assertEquals(emptyList<String>(), buildDependencyGraph(provider(PartialComponentSamples.NESTED)).notes)
        assertEquals(emptyList<String>(), buildDependencyGraph(provider(PartialComponentSamples.SOUND)).notes)
    }

    fun testGraphGivesNoNumberAfterBrokenImport() {
        val graph = buildDependencyGraph(provider(PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN))
        assertEquals(
            listOf(
                Triple("unnumbered-component:0", "component @0000001c", "number unknown, 0 exports"),
                Triple("unnumbered-component:1", "component @00000026", "number unknown, 0 exports"),
            ),
            graph.nestedComponents().map { Triple(it.id, it.label, it.sublabel) },
        )
        assertEquals(
            listOf(
                GraphNavigation.NestedBinary(0, isComponent = true, contentOffset = 28, contentSize = 8),
                GraphNavigation.NestedBinary(1, isComponent = true, contentOffset = 38, contentSize = 8),
            ),
            graph.nestedComponents().map { it.navigation },
        )
        assertEquals("instantiates component 1", graph.nodes.getValue("instance:0").sublabel)
        assertEquals(emptyList<GraphEdge>(), graph.drawnEdges())
    }

    fun testGraphKeepsNumberBeforeBrokenAlias() {
        val graph = buildDependencyGraph(provider(PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS))
        assertEquals(
            listOf(
                Triple("component:0", "component 0", "0 exports"),
                Triple("unnumbered-component:1", "component @0000001d", "number unknown, 0 exports"),
            ),
            graph.nestedComponents().map { Triple(it.id, it.label, it.sublabel) },
        )
        assertEquals(listOf(GraphEdge("component:0", "instance:0")), graph.drawnEdges())
    }

    fun testGraphOfReadableComponentKeepsNumbersAndEdges() {
        val graph = buildDependencyGraph(provider(PartialComponentSamples.COMPONENT_IMPORT_READABLE))
        assertEquals(
            listOf(
                Triple("component:1", "component 1", "0 exports"),
                Triple("component:2", "component 2", "0 exports"),
            ),
            graph.nestedComponents().map { Triple(it.id, it.label, it.sublabel) },
        )
        assertEquals(
            listOf(
                GraphEdge("component:1", "instance:0"),
                GraphEdge("component:1", "instance:0", "p"),
                GraphEdge("component:1", "export:0"),
            ),
            graph.drawnEdges(),
        )
    }

    fun testGraphNotesOfUnnumberedComponents() {
        fun notes(bytes: ByteArray) = buildDependencyGraph(provider(bytes)).notes
        assertEquals(listOf(noImports, noNumber), notes(PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN))
        assertEquals(listOf(noNumber), notes(PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS))
        assertEquals(emptyList<String>(), notes(PartialComponentSamples.COMPONENT_IMPORT_READABLE))
    }

    // Structure view

    fun testStructureViewEndsIncompleteFolderWithText() {
        val imports = folder(PartialComponentSamples.IMPORTS, "Import")
        assertEquals(listOf("a (ComponentImport 0)", someImports), imports.texts())
        assertTrue("the text has no place in the file to navigate to", imports.last().range.isEmpty())
        assertFalse(imports.last().canNavigate())

        assertEquals(
            listOf("a2 (ComponentExport 0)", "b2 (ComponentExport 1)", "c2 (ComponentExport 2)"),
            folder(PartialComponentSamples.IMPORTS, "Export").texts(),
        )
        assertEquals(
            listOf("d (ComponentExport 0)", someExports),
            folder(PartialComponentSamples.EXPORTS, "Export").texts(),
        )
    }

    fun testStructureViewFolderWithoutReadableEntryHasOnlyText() {
        assertEquals(listOf(noImports), folder(PartialComponentSamples.NO_IMPORT_READABLE, "Import").texts())
    }

    fun testStructureViewHasOneTextForTwoImportSections() {
        assertEquals(
            listOf("a (ComponentImport 0)", "b (ComponentImport 1)", someImports),
            folder(PartialComponentSamples.TWO_IMPORT_SECTIONS, "Import").texts(),
        )
    }

    fun testStructureViewOfReadableComponentHasNoText() {
        assertEquals(
            listOf("a (ComponentImport 0)", "b (ComponentImport 1)"),
            folder(PartialComponentSamples.SOUND, "Import").texts(),
        )
        assertEquals(3, folder(PartialComponentSamples.SOUND, "Export").size)
    }

    private fun provider(bytes: ByteArray) = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())

    private fun enrichedTab(bytes: ByteArray, name: String): TableTabDescriptor {
        val provider = provider(bytes)
        return WasmComponentTableTabsProvider().tableTabs(provider)
            .enrichComponentTabs(provider, LightVirtualFile("sample.wasm"), project)
            .single { it.name == name }
    }

    private fun TableTabDescriptor.names(): List<String> {
        val cell = columns.single { it.name == "Name" }.cellProvider
        return List(rowCount) { cell(it).representation }
    }

    private fun TableTabDescriptor.runTooltips(): List<String?> {
        val action = checkNotNull(rowAction) { "$name has no row action" }
        return List(rowCount) { action.tooltipProvider(it) }
    }

    private fun assertGraph(bytes: ByteArray, imports: List<String>, exports: List<String>) {
        val nodes = buildDependencyGraph(provider(bytes)).nodes.values
        assertEquals(imports, nodes.filter { it.kind == NodeKind.IMPORT }.map { it.label })
        assertEquals(exports, nodes.filter { it.kind == NodeKind.EXPORT }.map { it.label })
    }

    private fun DependencyGraph.nestedComponents() = nodes.values.filter { it.kind == NodeKind.NESTED_COMPONENT }

    /** The layout skips an edge when one of its nodes does not exist. */
    private fun DependencyGraph.drawnEdges() = edges.filter { it.fromId in nodes && it.toId in nodes }

    private fun folder(bytes: ByteArray, kind: String): List<HexanaStructureElement> =
        buildWasmComponentElements(provider(bytes), editor = null)
            .single { kind in it.presentation.presentableText.orEmpty() }
            .getChildren()
            .map { it as HexanaStructureElement }

    private fun List<HexanaStructureElement>.texts(): List<String?> = map { it.presentation.presentableText }
}
