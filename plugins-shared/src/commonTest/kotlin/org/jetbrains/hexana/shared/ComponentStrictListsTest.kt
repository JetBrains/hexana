package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.wasm.sections.WasmParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Consumers that must not work with half a list: names for running and composing a component. They fail on a broken
 * entry, unlike the tables on screen (see [ComponentPartialTableTabsTest]).
 */
class ComponentStrictListsTest {

    @Test
    fun import_names_fail_on_broken_import() {
        assertFailsWith<WasmParseException> { componentImportNames(PartialComponentSamples.IMPORTS) }
        assertEquals(setOf("a", "b"), componentImportNames(PartialComponentSamples.SOUND).toSet())
    }

    @Test
    fun export_names_fail_on_broken_export() {
        assertFailsWith<WasmParseException> { componentExportNames(PartialComponentSamples.EXPORTS) }
        assertEquals(setOf("a2", "b2", "c2"), componentExportNames(PartialComponentSamples.SOUND).toSet())
    }

    @Test
    fun strict_lists_still_fail_after_the_tables_were_built() {
        val provider = WasmComponentBinaryProvider(PartialComponentSamples.IMPORTS.toCommonByteBuffer())
        runCatching { WasmComponentTableTabsProvider().tableTabs(provider).forEach { it.rowCount } }

        assertFailsWith<WasmParseException> { provider.imports }
    }
}
