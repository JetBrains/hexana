package org.jetbrains.hexana.shared

import org.jetbrains.hexana.wasm.sections.WasmParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Bounds on `resolveViaFilesystem`'s directory walk: it must not descend into
 * build-output trees, must stop at a depth cap, and must honor a total-entry
 * budget. Without these it walked entire Rust `target/` trees on a background
 * thread and froze the IDE behind a contended read lock. The walk also leaves
 * out the main file, whose dependencies it looks for.
 */
class WasmDependencyResolverScanTest {

    /** In-memory filesystem; records every directory listed and file read so we can assert what was walked. */
    private class FakeFs(
        private val tree: Map<String, List<FileEntry>>,
        private val contents: Map<String, ByteArray> = emptyMap(),
        private val separator: Char = '/',
    ) : FileSystem {
        val listed = mutableListOf<String>()
        val read = mutableListOf<String>()
        override fun listEntries(dir: String): List<FileEntry> {
            listed.add(dir)
            return tree[dir] ?: emptyList()
        }
        override fun readFile(path: String): ByteArray? {
            read.add(path)
            return contents[path]
        }
        override fun fileExists(path: String) = tree.containsKey(path)
        override fun parentDir(path: String) = path.substringBeforeLast(separator, "")
        override fun joinPath(base: String, child: String) = "$base$separator$child"
        override fun pathRoot(path: String) = "/"
    }

    /** A file system with one directory, [dir], that lists [files] in the given order. */
    private fun oneDirectory(dir: String, vararg files: Pair<String, ByteArray>, separator: Char = '/') = FakeFs(
        tree = mapOf(dir to files.map { (name, _) -> FileEntry(name, isDirectory = false, isFile = true) }),
        contents = files.associate { (name, bytes) -> "$dir$separator$name" to bytes },
        separator = separator,
    )

    private fun component(hex: String): ByteArray =
        "00 61 73 6d 0d 00 01 00 $hex".split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /** A component that only exports `f`. */
    private val providerOfF = component("0b 07 01 00 01 66 05 00 00")

    /** A component with the function import `g` that exports it as `f`. */
    private val providerOfFNeedingG = component("07 05 01 40 00 01 00 0a 06 01 00 01 67 01 00 0b 07 01 00 01 66 01 00 00")

    /** A component that only exports `g`. */
    private val providerOfG = component("0b 07 01 00 01 67 05 00 00")

    /** A component with the function import `f` that exports it under the same name. */
    private val importsAndExportsF = component("07 05 01 40 00 01 00 0a 06 01 00 01 66 01 00 0b 07 01 00 01 66 01 00 00")

    /** Resolves `f` for [mainPath] in [fs], whose only directory is [dir]. */
    private fun resolveF(fs: FakeFs, dir: String = "/work", mainPath: String = "/work/main.wasm"): Map<String, String> =
        WasmDependencyResolver.resolveAllDependencies(listOf("f"), listOf(dir), mainPath, fs)

    private fun dir(vararg names: String) = names.map { FileEntry(it, isDirectory = true, isFile = false) }

    @Test
    fun `skip dirs are never listed`() {
        val fs = FakeFs(
            mapOf(
                "/root" to (dir("target", "node_modules", ".git", "src")),
                "/root/src" to emptyList(),
                "/root/target" to dir("huge"),
            ),
        )
        // One unresolved import so the scan does not early-exit.
        WasmDependencyResolver.resolveViaFilesystem(listOf("dep:1.0"), listOf("/root"), null, fs)

        assertTrue("/root/src" in fs.listed, "normal dirs are walked")
        assertTrue(fs.listed.none { it.contains("target") }, "target/ must be skipped: ${fs.listed}")
        assertTrue(fs.listed.none { it.contains("node_modules") }, "node_modules/ must be skipped")
        assertTrue(fs.listed.none { it.contains(".git") }, ".git/ must be skipped")
    }

    @Test
    fun `depth cap halts a deep chain`() {
        // A linear chain /d/d/d/... deeper than the cap; each level nests one dir.
        val tree = HashMap<String, List<FileEntry>>()
        var path = "/deep"
        repeat(40) {
            tree[path] = dir("d")
            path = "$path/d"
        }
        val fs = FakeFs(tree)
        WasmDependencyResolver.resolveViaFilesystem(listOf("dep:1.0"), listOf("/deep"), null, fs)

        // Root at depth 0 plus MAX_SCAN_DEPTH (8) levels = 9 dirs listed, not 40.
        assertEquals(9, fs.listed.size, "walk must stop at the depth cap, listed: ${fs.listed.size}")
    }

    @Test
    fun `entry budget bounds a wide fan-out`() {
        // A root with far more direct subdirectories than the entry budget.
        val subdirs = (0 until 50_000).map { FileEntry("s$it", isDirectory = true, isFile = false) }
        val tree = HashMap<String, List<FileEntry>>()
        tree["/wide"] = subdirs
        subdirs.forEach { tree["/wide/${it.name}"] = emptyList() }
        val fs = FakeFs(tree)
        WasmDependencyResolver.resolveViaFilesystem(listOf("dep:1.0"), listOf("/wide"), null, fs)

        // Root + at most MAX_SCAN_ENTRIES child listings, nowhere near 50k.
        assertTrue(fs.listed.size < 20_100, "entry budget must bound the walk, listed ${fs.listed.size}")
    }

    // The main file: its own exports never answer its imports, so it may have unreadable ones.

    @Test
    fun `main file with a broken export is not read`() {
        val fs = oneDirectory("/work", "main.wasm" to PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT)

        assertEquals(emptyMap(), resolveF(fs))
        assertEquals(emptyList(), fs.read)
    }

    @Test
    fun `scan goes on to the provider after the main file`() {
        val fs = oneDirectory(
            "/work",
            "main.wasm" to PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT,
            "provider.wasm" to providerOfF,
        )

        assertEquals(mapOf("f" to "/work/provider.wasm"), resolveF(fs))
        assertTrue("/work/main.wasm" !in fs.read, "read: ${fs.read}")
    }

    /** On Windows the IDE names the main file with `/`, while the directory listing gives `\`. */
    @Test
    fun `main file is recognized with either path separator`() {
        val main = "main.wasm" to PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT
        val listedWithSlash = oneDirectory("C:/work", main)
        assertEquals(emptyMap(), resolveF(listedWithSlash, "C:/work", mainPath = "C:\\work\\main.wasm"))
        assertEquals(emptyList(), listedWithSlash.read)

        val listedWithBackslash = oneDirectory("C:\\work", main, separator = '\\')
        assertEquals(emptyMap(), resolveF(listedWithBackslash, "C:\\work", mainPath = "C:/work/main.wasm"))
        assertEquals(emptyList(), listedWithBackslash.read)
    }

    @Test
    fun `readable main file is not its own dependency`() {
        assertEquals(emptyMap(), resolveF(oneDirectory("/work", "main.wasm" to importsAndExportsF)))
        assertEquals(
            mapOf("f" to "/work/provider.wasm"),
            resolveF(oneDirectory("/work", "main.wasm" to importsAndExportsF, "provider.wasm" to providerOfF)),
        )
    }

    /** The main file exports `g`, which its dependency imports; taking it would make a cycle. */
    @Test
    fun `main file is not the provider of its dependency`() {
        val main = "main.wasm" to PartialComponentSamples.RUN_READABLE
        val dependency = "dependency.wasm" to providerOfFNeedingG
        assertEquals(mapOf("f" to "/work/dependency.wasm"), resolveF(oneDirectory("/work", main, dependency)))
        assertEquals(
            mapOf("f" to "/work/dependency.wasm", "g" to "/work/other.wasm"),
            resolveF(oneDirectory("/work", main, dependency, "other.wasm" to providerOfG)),
        )
    }

    @Test
    fun `another file with a broken export still fails the scan`() {
        val fs = oneDirectory("/work", "broken.wasm" to PartialComponentSamples.EXPORTS, "provider.wasm" to providerOfF)

        assertFailsWith<WasmParseException> { resolveF(fs) }
    }
}
