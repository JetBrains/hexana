package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `WasmTableTabsProvider.availableTabNames` must advertise `Tags` and `Exceptions` for a module that only imports a
 * tag, because `tableTabs` yields them for such a module and a host that resolves tabs by name would lose both.
 * The check reads the import entries' kind only: it must not force the lazy parse of the code section.
 */
class WasmTagProbeTest {
    private val wasmTabs: WasmTableTabsProvider =
        TableTabsProviderRegistry.providers.filterIsInstance<WasmTableTabsProvider>().single()

    private fun probe(provider: WasmBinaryProvider): List<String> {
        val names = assertNotNull(wasmTabs.availableTabNames(provider, TableTabsContext(fileName = "synthetic.wasm")))
        return names.first
    }

    @Test
    fun aModuleThatOnlyImportsATagAdvertisesTagsAndExceptions() {
        val provider = WasmBinaryProvider(SyntheticWasmModules.importedTagOnly.toCommonByteBuffer())
        val module = assertNotNull(provider.wasmModule, "the synthetic module must parse")
        assertNull(module.exceptionSection, "the fixture has no tag section, only a tag import")
        val names = probe(provider)
        assertTrue("Tags" in names, "Tags must be advertised for an imported tag, got $names")
        assertTrue("Exceptions" in names, "Exceptions must be advertised for an imported tag, got $names")
    }

    @Test
    fun aModuleWithNoTagsAdvertisesNeither() {
        val provider = WasmBinaryProvider(SyntheticWasmModules.noTags.toCommonByteBuffer())
        assertNotNull(provider.wasmModule, "the synthetic module must parse")
        val names = probe(provider)
        assertFalse("Tags" in names, "no tag anywhere, got $names")
        assertFalse("Exceptions" in names, "no tag anywhere, got $names")
    }

    /**
     * The probe stays tag-based: a module with exports and code but no tags does not advertise `Exceptions`. Whether
     * such a module has an exception surface only the code walk can tell, and advertising it would make IntelliJ run
     * that walk for every module with exports. The language server finds such a tab through its remainder placeholder.
     */
    @Test
    fun aModuleWithExportsAndCodeButNoTagsDoesNotAdvertiseExceptions() {
        val provider = WasmBinaryProvider(SyntheticWasmModules.exportsAndCodeNoTags.toCommonByteBuffer())
        val module = assertNotNull(provider.wasmModule, "the synthetic module must parse")
        assertNotNull(module.exportSection, "the fixture has exports")
        assertNotNull(module.codeSection, "the fixture has code")
        val names = probe(provider)
        assertTrue("Exports" in names && "Functions" in names, "got $names")
        assertFalse("Tags" in names, "no tag anywhere, got $names")
        assertFalse("Exceptions" in names, "the probe must not advertise Exceptions for a tagless module, got $names")
    }

    /**
     * Laziness, observed on the bytes: reads are recorded only from the `availableTabNames` call on (building the
     * provider may scan section headers), and none of them may fall inside the code section's content.
     */
    @Test
    fun theTagProbeDoesNotReadTheCodeSection() {
        val modules = listOf(
            "imported tag" to SyntheticWasmModules.importedTagOnly,
            "no tags" to SyntheticWasmModules.noTags,
            "exports and code, no tags" to SyntheticWasmModules.exportsAndCodeNoTags,
        )
        for ((label, bytes) in modules) {
            val recorder = ReadRecordingBuffer(bytes.toCommonByteBuffer())
            val provider = WasmBinaryProvider(recorder)
            val module = assertNotNull(provider.wasmModule, label)
            val code = assertNotNull(module.codeSection, "$label: code section").contentRange
            recorder.clear()
            probe(provider)
            val intoCode = recorder.reads().filter { it.first <= code.last && code.first <= it.last }
            assertTrue(intoCode.isEmpty(), "$label: availableTabNames read the code section ($code): $intoCode")
        }
    }

    /** The committed fixture the server parity tests use imports a tag; both tabs must be advertised for it. */
    @Test
    fun helloWasmAdvertisesTagsAndExceptions() {
        val path = TabProbeFixtures.repoFile("ui-driver-tests/testData/projects/hexana_wasm_project/hello.wasm")
        val bytes = path.toFile().readBytes()
        val provider = WasmBinaryProvider(bytes.toCommonByteBuffer())
        val names = probe(provider)
        assertTrue("Tags" in names && "Exceptions" in names, "hello.wasm imports a tag, got $names")
    }
}
