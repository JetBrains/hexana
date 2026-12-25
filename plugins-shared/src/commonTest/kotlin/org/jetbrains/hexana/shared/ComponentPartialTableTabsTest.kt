package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tables of a component whose import or export section has an entry that cannot be decoded: the readable rows stay,
 * a text says that the list is incomplete, and the other tables of the file are not affected.
 */
class ComponentPartialTableTabsTest {

    @Test
    fun broken_import_keeps_readable_imports_and_every_other_tab() {
        val tabs = tabs(PartialComponentSamples.IMPORTS)

        assertTable(tabs, "Imports", listOf("a"), prologue = "Some imports could not be read. See the Problems tab.")
        assertTable(tabs, "Exports", listOf("a2", "b2", "c2"))
        assertEquals(1, tabs.getValue("Modules").rowCount)
        assertEquals(1, tabs.getValue("Components").rowCount)
        assertProblem(tabs, "import entry could not be decoded at offset 26", "ComponentImport")
    }

    @Test
    fun broken_export_keeps_readable_exports() {
        val tabs = tabs(PartialComponentSamples.EXPORTS)

        assertTable(tabs, "Exports", listOf("d"), prologue = "Some exports could not be read. See the Problems tab.")
        assertProblem(tabs, "export entry could not be decoded at offset 17", "ComponentExport")
    }

    @Test
    fun imports_tab_without_a_readable_import_says_so_instead_of_disappearing() {
        val tabs = tabs(PartialComponentSamples.NO_IMPORT_READABLE)

        assertTable(tabs, "Imports", emptyList(), empty = "No imports could be read. See the Problems tab.")
        assertProblem(tabs, "import entry could not be decoded at offset 11", "ComponentImport")
    }

    @Test
    fun file_that_ends_inside_the_import_section_keeps_the_imports_before_the_end() {
        val tabs = tabs(PartialComponentSamples.TRUNCATED)

        assertTable(tabs, "Imports", listOf("a"), prologue = "Some imports could not be read. See the Problems tab.")
        assertProblem(tabs, "import entry could not be decoded at offset 17", "ComponentImport")
    }

    @Test
    fun broken_second_import_section_keeps_the_imports_of_the_first() {
        val tabs = tabs(PartialComponentSamples.TWO_IMPORT_SECTIONS)

        assertTable(tabs, "Imports", listOf("a", "b"), prologue = "Some imports could not be read. See the Problems tab.")
    }

    @Test
    fun readable_component_has_no_text_and_no_problems_tab() {
        val sound = tabs(PartialComponentSamples.SOUND)
        assertTable(sound, "Imports", listOf("a", "b"))
        assertTable(sound, "Exports", listOf("a2", "b2", "c2"))
        assertTrue(PROBLEMS_TAB_NAME !in sound)

        val nested = tabs(PartialComponentSamples.NESTED)
        assertTable(nested, "Imports", listOf("f"))
        assertTable(nested, "Exports", listOf("f2", "i2"))
        assertTrue(PROBLEMS_TAB_NAME !in nested)
    }

    @Test
    fun component_without_import_section_has_no_imports_tab() {
        assertTrue("Imports" !in tabs(PartialComponentSamples.EXPORTS))
    }

    /** The texts send the user to the Problems tab, so it has to name the broken entry. */
    @Test
    fun problems_tab_names_the_broken_entry() {
        fun problems(bytes: ByteArray) =
            BinaryProblemsTableTabsProvider().tableTabs(WasmComponentBinaryProvider(bytes.toCommonByteBuffer()), TableTabsContext())
                .associateBy { it.name }

        assertProblem(problems(PartialComponentSamples.IMPORTS), "import entry could not be decoded at offset 26", "ComponentImport")
        assertProblem(problems(PartialComponentSamples.EXPORTS), "export entry could not be decoded at offset 17", "ComponentExport")
        assertProblem(problems(PartialComponentSamples.TRUNCATED), "import entry could not be decoded at offset 17", "ComponentImport")
    }

    private fun tabs(bytes: ByteArray): Map<String, TableTabDescriptor> {
        val provider = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())
        return TableTabsProviderRegistry.providers.flatMap { it.tableTabs(provider, TableTabsContext()) }.associateBy { it.name }
    }

    private fun assertTable(
        tabs: Map<String, TableTabDescriptor>,
        name: String,
        rows: List<String>,
        prologue: String? = null,
        empty: String? = null,
    ) {
        val tab = tabs.getValue(name)
        assertEquals(rows, tab.cells("Name"), "$name rows")
        assertEquals(prologue, tab.prologueText, "$name text above the rows")
        assertEquals(empty, tab.emptyMessage, "$name text without rows")
    }

    private fun assertProblem(tabs: Map<String, TableTabDescriptor>, message: String, location: String) {
        val problems = tabs.getValue(PROBLEMS_TAB_NAME)
        assertEquals(listOf(message), problems.cells("Message"))
        assertEquals(listOf(location), problems.cells("Location"))
        assertNull(problems.prologueText)
    }

    private fun TableTabDescriptor.cells(column: String): List<String> {
        val cell = columns.single { it.name == column }.cellProvider
        return List(rowCount) { cell(it).representation }
    }
}
