package org.jetbrains.hexana.ui

import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarInputStream
import java.util.zip.ZipFile
import kotlin.io.path.exists

/** Id of the companion plugin that carries the `@Remote` probes. It is built together with Hexana and never published. */
internal const val HEXANA_UI_TEST_PROBES_PLUGIN_ID = "org.jetbrains.hexana.uitest"

/** File name of the probes ZIP, both in the build folder and as a TeamCity artifact. */
internal const val HEXANA_UI_TEST_PROBES_ZIP_NAME = "ui-test-probes.zip"

private const val LOCAL_PROBES_ZIP_ENV = "HEXANA_LOCAL_PROBES_ZIP"
private const val PLUGIN_JAR_MARK = "Hexana-Plugin-Jar-Sha256"
private val PLUGIN_JAR_ENTRY = Regex("[^/]+/lib/idea-plugin-[^/]*(?<!-searchableOptions)\\.jar")

/**
 * Where the probes ZIP for a local [pluginZip] is: `HEXANA_LOCAL_PROBES_ZIP` if set, else
 * `../ui-test-probes/ui-test-probes.zip` next to the folder of [pluginZip]. Does not check that the file exists.
 */
internal fun localProbesZip(pluginZip: Path, lookup: (String) -> String? = System::getenv): Path =
    lookup(LOCAL_PROBES_ZIP_ENV)?.trim()?.ifBlank { null }?.let { Path.of(it).toAbsolutePath().normalize() }
        ?: pluginZip.toAbsolutePath().resolveSibling("../ui-test-probes/$HEXANA_UI_TEST_PROBES_ZIP_NAME").normalize()

/**
 * Fails unless [probesZip] was built together with [pluginZip]: the manifest attribute `Hexana-Plugin-Jar-Sha256` of
 * the probes jar must be the SHA-256 of Hexana's own jar in [pluginZip].
 */
internal fun requireMatchingProbes(pluginZip: Path, probesZip: Path) {
    val problem = when {
        !probesZip.exists() -> "The ZIP with the UI-test probes does not exist."
        else -> {
            val expected = pluginJarSha256(pluginZip)
            val mark = probesMark(probesZip)
            when {
                expected == null -> "The plugin ZIP does not contain exactly one Hexana jar (lib/idea-plugin-<version>.jar)."
                mark == null -> "The probes ZIP does not say which plugin jar it was built with ($PLUGIN_JAR_MARK)."
                mark != expected -> "The UI-test probes were built with another plugin jar: $PLUGIN_JAR_MARK is $mark, expected $expected."
                else -> return
            }
        }
    }
    error(
        "$problem\n  Plugin: $pluginZip\n  Probes: $probesZip\n" +
            "Build both with ./gradlew :idea-plugin:buildPlugin. For a plugin from TeamCity, the build that publishes the " +
            "plugin ZIP must also publish idea-plugin/build/ui-test-probes/$HEXANA_UI_TEST_PROBES_ZIP_NAME."
    )
}

private fun pluginJarSha256(pluginZip: Path): String? = ZipFile(pluginZip.toFile()).use { zip ->
    zip.entries().asSequence().singleOrNull { PLUGIN_JAR_ENTRY.matches(it.name) }?.let { entry ->
        val jar = zip.getInputStream(entry).use { it.readBytes() }
        MessageDigest.getInstance("SHA-256").digest(jar).joinToString("") { "%02x".format(it) }
    }
}

private fun probesMark(probesZip: Path): String? = ZipFile(probesZip.toFile()).use { zip ->
    zip.getEntry("ui-test-probes/lib/ui-test-probes.jar")?.let { entry ->
        JarInputStream(zip.getInputStream(entry)).use { it.manifest?.mainAttributes?.getValue(PLUGIN_JAR_MARK) }
    }
}
