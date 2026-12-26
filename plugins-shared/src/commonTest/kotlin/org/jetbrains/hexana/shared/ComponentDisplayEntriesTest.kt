package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.wasm.components.fullName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The readable part of an import or export list, and the texts that say that a part is missing. */
class ComponentDisplayEntriesTest {

    @Test
    fun readable_imports_and_whether_they_are_all() {
        assertImports(PartialComponentSamples.IMPORTS, listOf("a"), complete = false)
        assertImports(PartialComponentSamples.SOUND, listOf("a", "b"), complete = true)
        assertImports(PartialComponentSamples.TWO_IMPORT_SECTIONS, listOf("a", "b"), complete = false)
        assertImports(PartialComponentSamples.EXPORTS, emptyList(), complete = true)
        assertImports(PartialComponentSamples.NO_IMPORT_READABLE, emptyList(), complete = false)
        assertImports(PartialComponentSamples.TRUNCATED, listOf("a"), complete = false)
    }

    @Test
    fun readable_exports_and_whether_they_are_all() {
        assertExports(PartialComponentSamples.IMPORTS, listOf("a2", "b2", "c2"), complete = true)
        assertExports(PartialComponentSamples.SOUND, listOf("a2", "b2", "c2"), complete = true)
        assertExports(PartialComponentSamples.EXPORTS, listOf("d"), complete = false)
        assertExports(PartialComponentSamples.NO_IMPORT_READABLE, emptyList(), complete = true)
    }

    @Test
    fun texts_of_incomplete_list() {
        val some = DecodedEntries(listOf("x"), complete = false)
        assertEquals("Some imports could not be read. See the Problems tab.", some.prologueText("imports"))
        assertNull(some.emptyMessage("imports"))
        assertEquals("Some imports could not be read. See the Problems tab.", some.incompleteText("imports"))

        val none = DecodedEntries(emptyList<String>(), complete = false)
        assertNull(none.prologueText("exports"))
        assertEquals("No exports could be read. See the Problems tab.", none.emptyMessage("exports"))
        assertEquals("No exports could be read. See the Problems tab.", none.incompleteText("exports"))
    }

    @Test
    fun complete_list_has_no_text() {
        for (list in listOf(DecodedEntries(listOf("x"), complete = true), DecodedEntries(emptyList(), complete = true))) {
            assertNull(list.prologueText("imports"))
            assertNull(list.emptyMessage("imports"))
            assertNull(list.incompleteText("imports"))
        }
    }

    @Test
    fun count_labels() {
        assertEquals("3", entryCountLabel(3, complete = true))
        assertEquals("1 (incomplete)", entryCountLabel(1, complete = false))
        assertEquals("0 (incomplete)", entryCountLabel(0, complete = false))
    }

    @Test
    fun nested_component_label() {
        assertEquals("exports incomplete", nestedExportsLabel(provider(PartialComponentSamples.NESTED), 0))
        assertEquals("0 exports", nestedExportsLabel(provider(PartialComponentSamples.SOUND), 0))
    }

    @Test
    fun nested_component_nodes_after_broken_import() {
        assertNestedNodes(
            PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN,
            Triple("unnumbered-component:0", "component @0000001c", "number unknown, 0 exports"),
            Triple("unnumbered-component:1", "component @00000026", "number unknown, 0 exports"),
        )
    }

    @Test
    fun nested_component_nodes_around_broken_alias() {
        assertNestedNodes(
            PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS,
            Triple("component:0", "component 0", "0 exports"),
            Triple("unnumbered-component:1", "component @0000001d", "number unknown, 0 exports"),
        )
    }

    @Test
    fun nested_component_nodes_of_readable_component() {
        assertNestedNodes(
            PartialComponentSamples.COMPONENT_IMPORT_READABLE,
            Triple("component:1", "component 1", "0 exports"),
            Triple("component:2", "component 2", "0 exports"),
        )
    }

    @Test
    fun nested_component_node_without_number_and_with_broken_export() {
        assertNestedNodes(
            PartialComponentSamples.BROKEN_EXPORTS_AFTER_BROKEN_IMPORT,
            Triple("unnumbered-component:0", "component @00000012", "number unknown, exports incomplete"),
        )
    }

    @Test
    fun text_above_graph_with_unnumbered_component() {
        fun text(bytes: ByteArray) = unnumberedComponentsText(nestedComponentNodes(provider(bytes)).map { it.id })
        val expected = "Some nested components have no known number, so their edges are not shown. See the Problems tab."
        assertEquals(expected, text(PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN))
        assertEquals(expected, text(PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS))
        assertNull(text(PartialComponentSamples.COMPONENT_IMPORT_READABLE))
        assertNull(unnumberedComponentsText(emptyList()))
    }

    /** Each of [expected] is the id, label and second line of a nested component. */
    private fun assertNestedNodes(bytes: ByteArray, vararg expected: Triple<String, String, String>) =
        assertEquals(expected.toList(), nestedComponentNodes(provider(bytes)).map { Triple(it.id, it.label, it.sublabel) })

    private fun provider(bytes: ByteArray) = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())

    private fun assertImports(bytes: ByteArray, names: List<String>, complete: Boolean) {
        val imports = decodedComponentImports(provider(bytes))
        assertEquals(names to complete, imports.entries.map { it.fullName } to imports.complete)
    }

    private fun assertExports(bytes: ByteArray, names: List<String>, complete: Boolean) {
        val exports = decodedComponentExports(provider(bytes))
        assertEquals(names to complete, exports.entries.map { it.fullName } to exports.complete)
    }
}
