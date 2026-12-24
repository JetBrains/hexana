package org.jetbrains.hexana.wasm.components

import kotlin.test.Test
import kotlin.test.assertEquals

/** `canonversion` at the end of the name plus the `version-suffix` attribute is the full version (Binary.md). */
class ComponentFullNamesTest {

    /** Name and suffix to the expected full name and full version. */
    private val cases = listOf(
        Triple("wasi:http/types@0.2", ".6", "wasi:http/types@0.2.6" to "0.2.6"),
        Triple("a:b/c@1", ".2.3-rc.1+build", "a:b/c@1.2.3-rc.1+build" to "1.2.3-rc.1+build"),
        Triple("a:b/c@1.0.0", null, "a:b/c@1.0.0" to null),
        Triple("a:b/c", null, "a:b/c" to null),
        Triple("plain", null, "plain" to null),
        Triple("plain", "1.2.3", "plain1.2.3" to "1.2.3"),
    )

    @Test
    fun `import full name and version`() {
        for ((name, suffix, expected) in cases) {
            val import = WasmComponentImport(0, 0, name, suffix, ComponentExternInstance(0u))
            assertEquals(expected, import.fullName to import.fullVersion)
        }
    }

    @Test
    fun `declaration full names`() {
        for ((name, suffix, expected) in cases) {
            assertEquals(expected.first, ImportDeclaration(name, ComponentExternInstance(0u), suffix).fullName)
            assertEquals(expected.first, ExportDeclaration(name, ComponentExternInstance(0u), suffix).fullName)
        }
    }

    @Test
    fun `export full name and version`() {
        for ((name, suffix, expected) in cases) {
            val export = WasmComponentExport(0, 0, name, suffix, ComponentSortIndex(ComponentSort.Instance, 0u))
            assertEquals(expected, export.fullName to export.fullVersion)
        }
    }
}
