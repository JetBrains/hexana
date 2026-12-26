package org.jetbrains.hexana.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bounds on `resolveViaFilesystem`'s directory walk: it must not descend into
 * build-output trees, must stop at a depth cap, and must honor a total-entry
 * budget. Without these it walked entire Rust `target/` trees on a background
 * thread and froze the IDE behind a contended read lock. The walk also leaves
 * out the main file, whose dependencies it looks for.
 *
 * A file that was not read completely is never a provider. The scan skips it, goes on, and reports it when an
 * import stays open.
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

    /** A component whose only import is broken; it exports `f`. */
    private val providerOfFWithBrokenImport = component("0a 06 01 00 01 61 02 40 0b 07 01 00 01 66 05 00 00")

    private val coreModule = byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)

    /** Resolves `f` for [mainPath] in [fs], whose only directory is [dir]. */
    private fun resolveF(fs: FakeFs, dir: String = "/work", mainPath: String = "/work/main.wasm"): Map<String, String> =
        WasmDependencyResolver.resolveAllDependencies(listOf("f"), listOf(dir), mainPath, fs).resolved

    /** Resolves [imports] for `/work/main.wasm` in `/work` and checks the whole result. */
    private fun assertSearch(
        imports: List<String>,
        fs: FileSystem,
        resolved: Map<String, String> = emptyMap(),
        openImports: List<String> = emptyList(),
        skippedFiles: List<String> = emptyList(),
    ) {
        val search = WasmDependencyResolver.resolveAllDependencies(imports, listOf("/work"), "/work/main.wasm", fs)
        assertEquals(resolved, search.resolved)
        assertEquals(openImports, search.openImports)
        assertEquals(skippedFiles, search.skippedFiles)
    }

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

    // Files that were not read completely: skipped, and reported only when an import stays open.

    @Test
    fun `scan goes on past a broken file in either order`() {
        val broken = "broken.wasm" to PartialComponentSamples.EXPORTS
        val provider = "provider.wasm" to providerOfF

        assertSearch(listOf("f"), oneDirectory("/work", broken, provider), resolved = mapOf("f" to "/work/provider.wasm"))
        assertSearch(listOf("f"), oneDirectory("/work", provider, broken), resolved = mapOf("f" to "/work/provider.wasm"))
    }

    /** `d` is in the readable part of the export list. */
    @Test
    fun `readable part of a broken file is never a provider`() {
        val fs = oneDirectory("/work", "broken.wasm" to PartialComponentSamples.EXPORTS)

        assertSearch(listOf("d"), fs, openImports = listOf("d"), skippedFiles = listOf("/work/broken.wasm"))
    }

    @Test
    fun `file with an unknown export sort is skipped`() {
        val unknownSort = "u.wasm" to RunNeighbourSamples.UNKNOWN_EXPORT_SORT

        assertSearch(
            listOf("f"),
            oneDirectory("/work", unknownSort, "provider.wasm" to providerOfF),
            resolved = mapOf("f" to "/work/provider.wasm"),
        )
        assertSearch(listOf("u"), oneDirectory("/work", unknownSort), openImports = listOf("u"), skippedFiles = listOf("/work/u.wasm"))
    }

    @Test
    fun `complete provider is taken instead of one with unreadable imports`() {
        val broken = "a.wasm" to providerOfFWithBrokenImport

        assertSearch(
            listOf("f"),
            oneDirectory("/work", broken, "b.wasm" to providerOfF),
            resolved = mapOf("f" to "/work/b.wasm"),
        )
        assertSearch(listOf("f"), oneDirectory("/work", broken), openImports = listOf("f"), skippedFiles = listOf("/work/a.wasm"))
    }

    /**
     * A half-copied file. A cut between two sections leaves a shorter component without any broken part; such a file
     * is not reported, which is a known limit.
     */
    @Test
    fun `provider cut at any byte never fails the scan`() {
        val headerSize = 8
        val provider = RunNeighbourSamples.PROVIDER
        for (length in headerSize..provider.size) {
            val search = WasmDependencyResolver.resolveAllDependencies(
                listOf("x:y/f"),
                listOf("/work"),
                "/work/main.wasm",
                oneDirectory("/work", "provider.wasm" to provider.copyOf(length)),
            )
            val betweenSections = length == headerSize || length in RunNeighbourSamples.PROVIDER_SECTION_ENDS
            val complete = betweenSections && length > RunNeighbourSamples.PROVIDER_EXPORT_SECTION.last
            val message = "cut to $length bytes"
            assertEquals(if (complete) mapOf("x:y/f" to "/work/provider.wasm") else emptyMap(), search.resolved, message)
            assertEquals(if (complete) emptyList() else listOf("x:y/f"), search.openImports, message)
            assertEquals(if (betweenSections) emptyList() else listOf("/work/provider.wasm"), search.skippedFiles, message)
        }
    }

    @Test
    fun `transitive import that stays open is reported with the broken file`() {
        val provider = "a.wasm" to providerOfFNeedingG
        val broken = "broken.wasm" to PartialComponentSamples.EXPORTS

        for (fs in listOf(oneDirectory("/work", provider, broken), oneDirectory("/work", broken, provider))) {
            assertSearch(
                listOf("f"),
                fs,
                resolved = mapOf("f" to "/work/a.wasm"),
                openImports = listOf("g"),
                skippedFiles = listOf("/work/broken.wasm"),
            )
        }
    }

    /** The direct scan and the transitive scan both skip the file. */
    @Test
    fun `file skipped by two scans is listed once`() {
        val fs = oneDirectory("/work", "a.wasm" to providerOfFNeedingG, "broken.wasm" to PartialComponentSamples.EXPORTS)
        val search = WasmDependencyResolver.resolveAllDependencies(listOf("f", "h"), listOf("/work"), "/work/main.wasm", fs)

        assertEquals(listOf("g", "h"), search.openImports.sorted())
        assertEquals(listOf("/work/broken.wasm"), search.skippedFiles)
    }

    @Test
    fun `only a file that could be a provider is reported`() {
        val fs = FakeFs(
            tree = mapOf(
                "/work" to listOf("core.wasm", "closed.wasm", "text.wasm").map { FileEntry(it, isDirectory = false, isFile = true) },
            ),
            contents = mapOf("/work/core.wasm" to coreModule, "/work/text.wasm" to "not a module".encodeToByteArray()),
        )

        assertSearch(listOf("f"), fs, openImports = listOf("f"), skippedFiles = listOf("/work/closed.wasm"))
    }

    @Test
    fun `runtime import is never open`() {
        val broken = "broken.wasm" to PartialComponentSamples.EXPORTS

        assertSearch(listOf("wasi:io/streams@0.2.3"), oneDirectory("/work", broken))
        assertSearch(
            listOf("wasi:io/streams@0.2.3", "f"),
            oneDirectory("/work", broken),
            openImports = listOf("f"),
            skippedFiles = listOf("/work/broken.wasm"),
        )
    }

    /** The file was sound when the direct scan read it, and broken when its own imports are looked up. */
    @Test
    fun `provider that breaks after it was chosen is dropped`() {
        val sound = oneDirectory("/work", "a.wasm" to providerOfF)
        for (later in listOf(PartialComponentSamples.EXPORTS, null)) {
            var reads = 0
            val fs = object : FileSystem by sound {
                override fun readFile(path: String): ByteArray? = if (reads++ == 0) sound.readFile(path) else later
            }

            assertSearch(listOf("f"), fs, openImports = listOf("f"), skippedFiles = listOf("/work/a.wasm"))
        }
    }

    @Test
    fun `each file is read once per scan`() {
        val fs = oneDirectory("/work", "core.wasm" to coreModule, "g.wasm" to providerOfG, "f.wasm" to providerOfF)
        WasmDependencyResolver.resolveViaFilesystem(listOf("h"), listOf("/work"), null, fs)

        assertEquals(listOf("/work/core.wasm", "/work/g.wasm", "/work/f.wasm"), fs.read)
    }

    // openImports: what is still missing next to providers that are already known.

    private fun openImports(names: List<String>, known: Map<String, String>, files: Map<String, ByteArray>): List<String> =
        WasmDependencyResolver.openImports(names, known) { files[it] }

    @Test
    fun `no import is open when every name has a provider`() {
        assertEquals(emptyList(), openImports(listOf("f"), mapOf("f" to "/f.wasm"), mapOf("/f.wasm" to providerOfF)))
        assertEquals(
            emptyList(),
            openImports(
                listOf("f"),
                mapOf("f" to "/f.wasm", "g" to "/g.wasm"),
                mapOf("/f.wasm" to providerOfFNeedingG, "/g.wasm" to providerOfG),
            ),
        )
    }

    @Test
    fun `own import without a provider is open`() {
        val files = mapOf("/f.wasm" to providerOfF)
        assertEquals(listOf("h"), openImports(listOf("f", "h", "wasi:io/streams@0.2.3"), mapOf("f" to "/f.wasm"), files))
    }

    @Test
    fun `import of a known provider is open`() {
        assertEquals(listOf("g"), openImports(listOf("f"), mapOf("f" to "/f.wasm"), mapOf("/f.wasm" to providerOfFNeedingG)))
    }

    /** A name is open when no usable file covers it, and an unreadable file is not usable. */
    @Test
    fun `unreadable provider covers nothing`() {
        val known = mapOf("f" to "/f.wasm")
        assertEquals(listOf("f"), openImports(listOf("f"), known, mapOf("/f.wasm" to providerOfFWithBrokenImport)))
        assertEquals(listOf("f"), openImports(listOf("f"), known, emptyMap()))
    }

    @Test
    fun `provider with another version covers the import`() {
        assertEquals(
            emptyList(),
            openImports(listOf("x:y/f@1.0.0"), mapOf("x:y/f@2.0.0" to "/f.wasm"), mapOf("/f.wasm" to RunNeighbourSamples.PROVIDER)),
        )
    }
}
