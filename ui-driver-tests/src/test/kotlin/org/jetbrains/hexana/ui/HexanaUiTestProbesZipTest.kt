package org.jetbrains.hexana.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HexanaUiTestProbesZipTest {
    @TempDir
    lateinit var dir: Path

    private val pluginJar = "plugin jar".toByteArray()
    private val searchableOptionsJar = "searchable options jar".toByteArray()

    @Test
    fun matchingPairIsAccepted() {
        requireMatchingProbes(pluginZip(), probesZip(mark = sha256(pluginJar)))
    }

    @Test
    fun searchableOptionsJarIsNotTakenWhereverItStands() {
        val probes = probesZip(mark = sha256(pluginJar))
        requireMatchingProbes(pluginZip("options-first.zip", optionsFirst = true), probes)
        requireMatchingProbes(pluginZip("options-last.zip", optionsFirst = false), probes)
    }

    @Test
    fun markOfTheSearchableOptionsJarIsRefused() {
        assertRefused(pluginZip(), probesZip(mark = sha256(searchableOptionsJar)))
    }

    @Test
    fun changedPluginJarIsRefused() {
        assertRefused(pluginZip(jar = "another plugin jar".toByteArray()), probesZip(mark = sha256(pluginJar)))
    }

    @Test
    fun missingMarkIsRefused() {
        assertRefused(pluginZip(), probesZip(mark = null))
    }

    @Test
    fun missingProbesZipIsRefused() {
        assertRefused(pluginZip(), dir.resolve("absent").resolve("ui-test-probes.zip"))
    }

    @Test
    fun probesZipIsFoundNextToTheDistributionsFolder() {
        val plugin = dir.resolve("build/distributions/hexana-1.0.zip")

        assertEquals(dir.resolve("build/ui-test-probes/ui-test-probes.zip"), localProbesZip(plugin) { null })
    }

    @Test
    fun blankVariableMeansTheDefaultPlace() {
        val plugin = dir.resolve("build/distributions/hexana-1.0.zip")

        assertEquals(dir.resolve("build/ui-test-probes/ui-test-probes.zip"), localProbesZip(plugin) { "  " })
    }

    @Test
    fun variableOverridesTheDefaultPlace() {
        val plugin = dir.resolve("build/distributions/hexana-1.0.zip")
        val probes = dir.resolve("elsewhere/probes.zip")

        val found = localProbesZip(plugin) { name -> probes.toString().takeIf { name == "HEXANA_LOCAL_PROBES_ZIP" } }

        assertEquals(probes, found)
    }

    @Test
    fun interruptedDownloadLeavesNoFileToReuse() {
        val target = dir.resolve("cache/ui-test-probes.zip")

        assertThrows(IOException::class.java) {
            HexanaTeamCityArtifacts.writeCompletely(target) { output ->
                output.write("half".toByteArray())
                throw IOException("connection lost")
            }
        }

        assertEquals(emptyList<String>(), fileNames(target.parent))
    }

    @Test
    fun completeDownloadGetsItsName() {
        val target = dir.resolve("cache/ui-test-probes.zip")

        HexanaTeamCityArtifacts.writeCompletely(target) { it.write("whole".toByteArray()) }

        assertEquals("whole", Files.readString(target))
        assertEquals(listOf("ui-test-probes.zip"), fileNames(target.parent))
    }

    private fun fileNames(directory: Path): List<String> =
        Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() }

    private fun assertRefused(pluginZip: Path, probesZip: Path) {
        // Not NotImplementedError and the like: a refusal is an ordinary exception with a message for the reader.
        val message = assertThrows(RuntimeException::class.java) { requireMatchingProbes(pluginZip, probesZip) }.message.orEmpty()
        assertTrue(pluginZip.toString() in message, "The plugin ZIP is not named: $message")
        assertTrue(probesZip.toString() in message, "The probes ZIP is not named: $message")
        assertTrue("./gradlew :idea-plugin:buildPlugin" in message, "The remedy is not named: $message")
    }

    private fun pluginZip(
        name: String = "hexana-1.0.zip",
        jar: ByteArray = pluginJar,
        optionsFirst: Boolean = true,
    ): Path {
        val own = "hexana/lib/idea-plugin-1.0.jar" to jar
        val options = "hexana/lib/idea-plugin-1.0-searchableOptions.jar" to searchableOptionsJar
        val library = "hexana/lib/binaryProvider-jvm.jar" to "library".toByteArray()
        return zip(name, if (optionsFirst) listOf(options, library, own) else listOf(own, library, options))
    }

    private fun probesZip(mark: String?): Path {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        mark?.let { manifest.mainAttributes.putValue("Hexana-Plugin-Jar-Sha256", it) }
        val jar = ByteArrayOutputStream().also { JarOutputStream(it, manifest).close() }.toByteArray()
        return zip("ui-test-probes.zip", listOf("ui-test-probes/lib/ui-test-probes.jar" to jar))
    }

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): Path {
        val file = dir.resolve(name)
        ZipOutputStream(Files.newOutputStream(file)).use { output ->
            for ((entryName, content) in entries) {
                output.putNextEntry(ZipEntry(entryName))
                output.write(content)
                output.closeEntry()
            }
        }
        return file
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
