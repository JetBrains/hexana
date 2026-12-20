package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.providers.createBinaryProvider
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Committed binaries found in the repository, plus a few generated archives, for the tab probe contract. */
internal object TabProbeFixtures {
    private const val MAX_FIXTURE_BYTES = 16L shl 20
    private const val MAX_PER_EXTENSION = 8

    /** Extensions of the formats whose providers have probes, or that other providers must ignore cheaply. */
    private val extensions = setOf(
        "wasm", "webcil", "cwasm", "elf", "so", "o", "exe", "dll", "coff", "lib", "a",
        "zip", "jar", "apk", "aar", "tar", "dex", "arsc", "resources", "pcap", "pcapng", "pb", "binpb",
        "parquet", "arrow", "arrow_file", "feather", "stream", "gguf", "safetensors", "pdb",
    )

    /** Directories that hold build output or tool state, never fixtures. */
    private val skippedDirs = setOf("build", "node_modules", ".gradle", ".git", "out", "target", ".intellijPlatform", ".idea")

    /** Roots searched for committed fixtures, relative to the repository root. */
    private val roots = listOf(
        "parsing", "ui-driver-tests/testData", "plugins-shared/src", "binaryProvider/src", "wasmParser/src/commonTest/resources",
        "debugInfo", "disassembly",
    )

    val repoRoot: Path by lazy {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null && !Files.exists(dir.resolve("settings.gradle.kts"))) dir = dir.parent
        checkNotNull(dir) { "repository root not found from ${Path.of("").toAbsolutePath()}" }
    }

    fun repoFile(relative: String): Path {
        val path = repoRoot.resolve(relative)
        check(Files.isRegularFile(path)) { "missing fixture $path" }
        return path
    }

    /** Always checked, whatever the directory walk finds: one per format the design names, where committed. */
    private val pinned = listOf(
        "ui-driver-tests/testData/projects/hexana_wasm_project/hello.wasm",
        "ui-driver-tests/testData/projects/hexana_wasm_project/hello_component.wasm",
        "ui-driver-tests/testData/projects/hexana_wasm_project/exceptions-surface.wasm",
        // Tagless, with an exception surface: the one case the known Wasm / Exceptions gap covers.
        "debugInfo/dwarf-fixtures/test-data/wasm32/dwarf-memvars.wasm",
        "parsing/native-fixtures/test-data/pe/sample-clr.webcil.wasm",
        "parsing/native-fixtures/test-data/elf/sample.elf",
        "parsing/native-fixtures/test-data/macho/sample-arm64.o",
        "parsing/native-fixtures/test-data/pe/sample.exe",
        "parsing/native-fixtures/test-data/pe/sample-clr.exe",
        "parsing/native-fixtures/test-data/pe/sample.pdb",
        "parsing/native-fixtures/test-data/pe/sample.resources",
        "parsing/mlmodel/test-data/tiny.gguf",
        "parsing/mlmodel/test-data/tiny.safetensors",
        "plugins-shared/src/jvmTest/resources/alltypes_plain.parquet",
        "plugins-shared/src/jvmTest/resources/generated_primitive.stream",
        "plugins-shared/src/jvmTest/resources/generated_null_trivial.arrow_file",
    )

    private fun isFixture(path: Path): Boolean {
        if (!path.isRegularFile()) return false
        val relative = repoRoot.relativize(path)
        if ((0 until relative.nameCount).any { relative.getName(it).toString() in skippedDirs }) return false
        return path.extension.lowercase() in extensions && Files.size(path) in 1..MAX_FIXTURE_BYTES
    }

    /** Fixture name to bytes, deterministic order. */
    val all: List<Pair<String, ByteArray>> by lazy {
        val walked = roots.map { repoRoot.resolve(it) }.filter { Files.isDirectory(it) }.flatMap { root ->
            Files.walk(root).use { stream -> stream.filter(::isFixture).toList() }
        }.sortedBy { it.toString() }
            .groupBy { it.extension.lowercase() }
            .flatMap { (_, paths) -> paths.take(MAX_PER_EXTENSION) }
        val explicit = pinned.map { repoRoot.resolve(it) }.filter { Files.isRegularFile(it) }
        val committed = (explicit + walked).map { it.toAbsolutePath().normalize() }.distinct()
            .map { repoRoot.relativize(it).toString() to Files.readAllBytes(it) }
        committed + listOf(
            "generated/sample.zip" to zipBytes(),
            "generated/sample.tar" to tarBytes(),
            "synthetic/imported-tag.wasm" to SyntheticWasmModules.importedTagOnly,
            "synthetic/no-tags.wasm" to SyntheticWasmModules.noTags,
            "synthetic/exports-and-code.wasm" to SyntheticWasmModules.exportsAndCodeNoTags,
        )
    }

    private fun zipBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("hello.txt"))
            zip.write("hello hello hello".repeat(20).encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("dir/module.wasm"))
            zip.write(SyntheticWasmModules.importedTagOnly)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    /** A one-entry USTAR archive followed by the two zero blocks that end it. */
    private fun tarBytes(): ByteArray {
        val content = "tar entry content\n".encodeToByteArray()
        val header = ByteArray(512)
        fun put(offset: Int, text: String) = text.encodeToByteArray().copyInto(header, offset)
        put(0, "hello.txt")
        put(100, "0000644\u0000")
        put(108, "0000000\u0000")
        put(116, "0000000\u0000")
        put(124, "%011o\u0000".format(content.size))
        put(136, "%011o\u0000".format(1_700_000_000L))
        put(148, "        ")
        header[156] = '0'.code.toByte()
        put(257, "ustar\u0000")
        put(263, "00")
        val checksum = header.sumOf { it.toInt() and 0xFF }
        put(148, "%06o\u0000 ".format(checksum))
        val padded = content.copyOf((content.size + 511) / 512 * 512)
        return header + padded + ByteArray(1024)
    }
}

/**
 * The probe contract: for every registry provider whose `availableTabNames` is non-null, the advertised ordinary names
 * are a superset of the names `tableTabs` returns, and the advertised grouped names a superset of the names
 * `groupedTabs` returns, for the same provider and context. Over-advertising is allowed. Under-advertising loses the
 * tab on every host that resolves tabs only by name (IntelliJ), so it is allowed only as a known gap listed in
 * [KNOWN_GAPS]; the language server still shows such a tab through its remainder placeholder.
 *
 * Order consistency: for the names both lists contain, the probe lists them in `tableTabs` order (and the grouped
 * probe in `groupedTabs` order). The language server orders a remainder tab by the probe index of the advertised
 * name before it, which matches the in-process order only under this rule.
 */
class TabProbeCompletenessTest {
    private class Violation(val fixture: String, val provider: String, val kind: String, val missing: Set<String>) {
        override fun toString() = "$fixture: ${provider} does not advertise $kind $missing"
    }

    /** A documented under-advertisement: [provider] may leave out tab [name] for a binary that [applies] to. */
    private class KnownGap(
        val provider: String,
        val name: String,
        val reason: String,
        val applies: (BinaryProvider) -> Boolean,
    ) {
        override fun toString() = "$provider / $name ($reason)"
    }

    private companion object {
        val KNOWN_GAPS: List<KnownGap> = listOf(
            KnownGap(
                provider = "WasmTableTabsProvider",
                name = "Exceptions",
                // Whether a module without tags has an exception surface (an exported function's unguarded call to
                // an import, or a call_indirect) only the exceptionPropagation code walk can tell. Advertising the tab
                // for every module with exports would make IntelliJ run that walk for every such module.
                reason = "tagless module: only the code walk can tell",
                applies = { provider ->
                    provider is WasmBinaryProvider &&
                        provider.wasmModule?.exceptionSection == null &&
                        (provider.exceptionTags?.count ?: 0) == 0
                },
            ),
        )
    }

    @Test
    fun everyProbeAdvertisesEveryTabItsProviderYields() {
        val fixtures = TabProbeFixtures.all
        assertTrue(fixtures.size >= 10, "too few fixtures found: ${fixtures.map { it.first }}")
        val violations = mutableListOf<Violation>()
        val orderViolations = mutableListOf<String>()
        val usedGaps = mutableSetOf<KnownGap>()
        val skipped = mutableListOf<String>()
        for ((name, bytes) in fixtures) {
            val fileName = name.substringAfterLast('/')
            val provider = runCatching { createBinaryProvider(bytes.toCommonByteBuffer(), fileName) }.getOrElse {
                skipped += "$name: provider failed (${it.message})"
                continue
            }
            val context = TableTabsContext(fileName = fileName)
            for (tabs in TableTabsProviderRegistry.providers) {
                val tabsName = tabs::class.simpleName ?: tabs.toString()
                val advertised = runCatching { tabs.availableTabNames(provider, context) }.getOrElse {
                    skipped += "$name: $tabsName probe threw (${it.message})"
                    continue
                } ?: continue
                val ordinary = runCatching { tabs.tableTabs(provider, context).map { it.name } }.getOrElse {
                    skipped += "$name: $tabsName tableTabs threw (${it.message})"
                    continue
                }
                val grouped = runCatching {
                    tabs.groupedTabs(provider, context)
                        .filter { it.innerTabs.isNotEmpty() || it.emptyMessage != null }
                        .map { it.name }
                }.getOrElse {
                    skipped += "$name: $tabsName groupedTabs threw (${it.message})"
                    continue
                }
                fun allowed(missing: Set<String>): Set<String> = missing.filterTo(mutableSetOf()) { tab ->
                    val gap = KNOWN_GAPS.firstOrNull { it.provider == tabsName && it.name == tab && it.applies(provider) }
                        ?: return@filterTo false
                    usedGaps += gap
                    true
                }
                val missingOrdinary = (ordinary.toSet() - advertised.first.toSet()).let { it - allowed(it) }
                val missingGrouped = (grouped.toSet() - advertised.second.toSet()).let { it - allowed(it) }
                if (missingOrdinary.isNotEmpty()) violations += Violation(name, tabsName, "tabs", missingOrdinary)
                if (missingGrouped.isNotEmpty()) violations += Violation(name, tabsName, "groups", missingGrouped)

                val probeOrder = advertised.first.filter { it in ordinary }
                val tableOrder = ordinary.filter { it in advertised.first }.distinct()
                if (probeOrder.distinct() != tableOrder) orderViolations += "$name: $tabsName probe $probeOrder, tableTabs $tableOrder"
                val groupProbeOrder = advertised.second.filter { it in grouped }
                val groupOrder = grouped.filter { it in advertised.second }.distinct()
                if (groupProbeOrder.distinct() != groupOrder) {
                    orderViolations += "$name: $tabsName grouped probe $groupProbeOrder, groupedTabs $groupOrder"
                }
            }
        }
        if (skipped.isNotEmpty()) println("TabProbeCompletenessTest skipped:\n" + skipped.joinToString("\n"))
        assertTrue(violations.isEmpty(), "probe under-advertises:\n" + violations.joinToString("\n"))
        assertTrue(orderViolations.isEmpty(), "probe order differs from tableTabs order:\n" + orderViolations.joinToString("\n"))
        // A gap that no fixture needs is stale: remove it from the list, or the probe has started over-advertising.
        val stale = KNOWN_GAPS.filter { it !in usedGaps }
        assertTrue(stale.isEmpty(), "known gaps no fixture needs: $stale")
    }

    @Test
    fun aModuleWithExportsAndCodeButNoTagsDoesNotAdvertiseExceptions() {
        val provider = WasmBinaryProvider(SyntheticWasmModules.exportsAndCodeNoTags.toCommonByteBuffer())
        val wasmTabs = TableTabsProviderRegistry.providers.filterIsInstance<WasmTableTabsProvider>().single()
        val names = assertNotNull(wasmTabs.availableTabNames(provider, TableTabsContext(fileName = "exports.wasm")))
        assertTrue("Exceptions" !in names.first, "the probe stays tag-based, got ${names.first}")
    }

    @Test
    fun aSyntheticModuleWithOnlyAnImportedTagAdvertisesTagsAndExceptions() {
        val provider = WasmBinaryProvider(SyntheticWasmModules.importedTagOnly.toCommonByteBuffer())
        val wasmTabs = TableTabsProviderRegistry.providers.filterIsInstance<WasmTableTabsProvider>().single()
        val names = assertNotNull(wasmTabs.availableTabNames(provider, TableTabsContext(fileName = "imported-tag.wasm")))
        assertTrue("Tags" in names.first && "Exceptions" in names.first, "got ${names.first}")
    }
}
