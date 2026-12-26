package org.jetbrains.hexana.vscode.lib

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The extension host passes plain JavaScript objects, so their properties must be read by their JavaScript names. */
class DependencyResolverTest {

    private fun component(hex: String): ByteArray =
        "00 61 73 6d 0d 00 01 00 $hex".split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /** A component with the function import `f`. */
    private val main = component("07 05 01 40 00 01 00 0a 06 01 00 01 66 01 00")

    /** A component that only exports `f`. */
    private val providerOfF = component("0b 07 01 00 01 66 05 00 00")

    private fun entry(name: String, isDirectory: Boolean): dynamic {
        val entry = js("({})")
        entry.name = name
        entry.isDirectory = isDirectory
        entry.isFile = !isDirectory
        return entry
    }

    private fun fileSystem(directories: Map<String, Array<dynamic>>, files: Map<String, ByteArray>): FileSystemAccess {
        val fs = js("({})")
        fs.listDirectory = { dir: String -> directories[dir] ?: emptyArray<dynamic>() }
        fs.readFile = { path: String -> files[path] }
        fs.joinPath = { base: String, child: String -> "$base/$child" }
        return fs.unsafeCast<FileSystemAccess>()
    }

    private fun resolveF(fs: FileSystemAccess): List<ResolvedDep> =
        resolveAllDependencies(arrayOf("f"), arrayOf("/work"), "/work/main.wasm", fs).resolved.toList()

    @Test
    fun componentAloneInItsFolderHasNoDependencies() {
        val fs = fileSystem(
            directories = mapOf("/work" to arrayOf(entry("main.wasm", isDirectory = false))),
            files = mapOf("/work/main.wasm" to main),
        )

        assertEquals(emptyList(), resolveF(fs))
    }

    @Test
    fun providerInSubdirectoryIsFound() {
        val fs = fileSystem(
            directories = mapOf(
                "/work" to arrayOf(entry("main.wasm", isDirectory = false), entry("deps", isDirectory = true)),
                "/work/deps" to arrayOf(entry("provider.wasm", isDirectory = false)),
            ),
            files = mapOf("/work/main.wasm" to main, "/work/deps/provider.wasm" to providerOfF),
        )

        assertEquals(listOf(ResolvedDep("f", "/work/deps/provider.wasm")), resolveF(fs))
    }

    /** The scan of `/work` for `f`, next to a file whose export list cannot be read to its end. */
    private fun resolveNextToBrokenFile(vararg providers: String): DependencyResolution {
        val broken = component("0b 0f 02 00 01 64 05 00 00 00 01 65 05 00 01 02 40")
        val names = listOf("main.wasm", "broken.wasm") + providers
        val fs = fileSystem(
            directories = mapOf("/work" to names.map { entry(it, isDirectory = false) }.toTypedArray()),
            files = mapOf("/work/main.wasm" to main, "/work/broken.wasm" to broken) + providers.associate { "/work/$it" to providerOfF },
        )
        return resolveAllDependencies(arrayOf("f"), arrayOf("/work"), "/work/main.wasm", fs)
    }

    /** Read as TypeScript reads it: by the JavaScript name. */
    private fun warningOf(resolution: DependencyResolution): Any? {
        assertTrue(js("'warning' in resolution").unsafeCast<Boolean>(), "the result has no property 'warning'")
        return resolution.asDynamic().warning
    }

    @Test
    fun brokenFileIsSkippedWithoutAWarningWhenAProviderExists() {
        val resolution = resolveNextToBrokenFile("provider.wasm")

        assertEquals(listOf(ResolvedDep("f", "/work/provider.wasm")), resolution.resolved.toList())
        assertNull(warningOf(resolution))
    }

    @Test
    fun brokenFileIsNamedInTheWarningWhenTheImportStaysOpen() {
        val resolution = resolveNextToBrokenFile()

        assertEquals(emptyList(), resolution.resolved.toList())
        assertEquals(
            "No component was found that exports 'f'. Skipped because it could not be read completely: broken.wasm. " +
                "Starting without this import.",
            warningOf(resolution),
        )
    }
}
