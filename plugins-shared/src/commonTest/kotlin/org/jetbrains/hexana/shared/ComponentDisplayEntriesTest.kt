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
