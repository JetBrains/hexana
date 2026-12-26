package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Writes the samples to `plugins-shared/build/partial-components/` for opening by hand, and proves that the files
 * have the broken entries the tests rely on.
 */
class PartialComponentSampleFilesTest {

    @Test
    fun sample_files_have_the_expected_problems() {
        val samples = listOf(
            Triple("I", PartialComponentSamples.IMPORTS, listOf(26)),
            Triple("S", PartialComponentSamples.SOUND, emptyList()),
            Triple("E", PartialComponentSamples.EXPORTS, listOf(17)),
            Triple("Z", PartialComponentSamples.NO_IMPORT_READABLE, listOf(11)),
            Triple("T", PartialComponentSamples.TRUNCATED, listOf(17)),
            Triple("N", PartialComponentSamples.NESTED, emptyList()),
            Triple("R", PartialComponentSamples.RUN_WITH_BROKEN_IMPORT, listOf(11)),
            Triple("C", PartialComponentSamples.RUN_READABLE, emptyList()),
            Triple("X", PartialComponentSamples.RUN_WITH_BROKEN_EXPORT, listOf(34)),
            Triple("Y", PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT, listOf(49)),
            Triple("P", PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN, listOf(16)),
            Triple("Q", PartialComponentSamples.COMPONENT_IMPORT_READABLE, emptyList()),
            Triple("V", PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS, listOf(21)),
            Triple("W", PartialComponentSamples.BROKEN_EXPORTS_AFTER_BROKEN_IMPORT, listOf(11)),
        )
        val directory = File("build/partial-components").apply { mkdirs() }

        for ((name, bytes, offsets) in samples) {
            val file = File(directory, "$name.wasm")
            file.writeBytes(bytes)
            val provider = WasmComponentBinaryProvider(file.readBytes().toCommonByteBuffer())
            assertEquals(offsets, provider.parseProblems.map { it.byteOffset }, file.name)
        }
        // For screen checks only; `WasmDependencyResolverScanTest` proves that its export list cannot be read.
        File(directory, "U.wasm").writeBytes(RunNeighbourSamples.UNKNOWN_EXPORT_SORT)
    }
}
