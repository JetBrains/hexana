package org.jetbrains.hexana.run

import com.intellij.openapi.application.runWriteAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.ui.PartialComponentSamples

/**
 * The index knows the readable exports of a component with a broken export, for navigation. Such a component must not
 * become a dependency: composing it needs all its exports.
 */
class WasmDependencyResolverIndexTest : BasePlatformTestCase() {

    private val brokenExport = "broken.wasm" to PartialComponentSamples.EXPORTS

    /** A component that only exports `d`. */
    private val provider = "provider.wasm" to bytes("00 61 73 6d 0d 00 01 00 0b 07 01 00 01 64 05 00 00")

    /** A component with the function import `d`. */
    private val componentConsumer = bytes("00 61 73 6d 0d 00 01 00 07 05 01 40 00 01 00 0a 06 01 00 01 64 01 00")

    /** A core module with the function import `d`.`f`. */
    private val coreConsumer = bytes("00 61 73 6d 01 00 00 00 01 04 01 60 00 00 02 07 01 01 64 01 66 00 00")

    fun testSoundProviderIsTakenWhenBrokenFileIsOlder() = assertSoundProviderIsTaken(brokenExport, provider)

    fun testSoundProviderIsTakenWhenBrokenFileIsNewer() = assertSoundProviderIsTaken(provider, brokenExport)

    fun testFileWithBrokenExportIsNoDependency() {
        createFiles(brokenExport)
        assertEquals("component", emptyList<String>(), fileNamesFor(componentConsumer))
        assertEquals("core module", emptyList<String>(), fileNamesFor(coreConsumer))
    }

    fun testRejectedFileIsReportedWhenTheImportStaysOpen() {
        createFiles(brokenExport)
        for (consumer in listOf(componentConsumer, coreConsumer)) {
            val search = WasmDependencyResolver.resolveDependencies(consumer.toCommonByteBuffer(), project)
            assertEquals(listOf("d"), search.openImports)
            assertEquals(listOf("broken.wasm"), search.skippedFiles.map { it.substringAfterLast('/') })
        }
    }

    fun testRejectedFileIsNotReportedWhenAProviderIsFound() {
        createFiles(brokenExport, provider)
        val search = WasmDependencyResolver.resolveDependencies(componentConsumer.toCommonByteBuffer(), project)
        assertEquals(emptyList<String>(), search.openImports)
        assertEquals(emptyList<String>(), search.skippedFiles)
    }

    private fun assertSoundProviderIsTaken(vararg files: Pair<String, ByteArray>) {
        createFiles(*files)
        assertEquals("component", listOf("provider.wasm"), fileNamesFor(componentConsumer))
        assertEquals("core module", listOf("provider.wasm"), fileNamesFor(coreConsumer))
    }

    private fun createFiles(vararg files: Pair<String, ByteArray>) {
        for ((name, content) in files) {
            val file = myFixture.tempDirFixture.createFile(name)
            runWriteAction { file.setBinaryContent(content) }
        }
    }

    /** Names of the files that provide the imports of [consumer]; its only import is `d`. */
    private fun fileNamesFor(consumer: ByteArray): List<String> {
        val resolved = WasmDependencyResolver.resolveDependencies(consumer.toCommonByteBuffer(), project).resolved
        assertTrue("resolved: $resolved", resolved.keys.all { it == "d" })
        return resolved.values.map { it.substringAfterLast('/') }
    }

    private fun bytes(hex: String): ByteArray = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
}
