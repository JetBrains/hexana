package org.jetbrains.hexana.shared

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** The bytes in [RunNeighbourSamples] and the files that the VS Code and screen checks use are the same. */
class RunNeighbourSampleFilesTest {

    private fun fixture(name: String): ByteArray = File("../vscode-plugin/test/fixtures/run/$name").readBytes()

    @Test
    fun samples_are_the_fixture_files() {
        assertContentEquals(fixture("consumer.wasm"), RunNeighbourSamples.CONSUMER)
        assertContentEquals(fixture("provider.wasm"), RunNeighbourSamples.PROVIDER)
    }
}
