package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.io.MappedFileBytes
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.ElfBinaryProvider
import org.jetbrains.hexana.providers.GenericBinaryProvider
import org.jetbrains.hexana.providers.MAX_BINARY_WINDOW_BYTES
import org.jetbrains.hexana.providers.MachOBinaryProvider
import org.jetbrains.hexana.providers.PeBinaryProvider
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.providers.ZipBinaryProvider
import org.jetbrains.hexana.providers.createBinaryProvider
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A file the table and structure parity tests open. */
internal class Fixture(val label: String, val path: Path) {
    val fileName: String get() = path.fileName.toString()

    override fun toString(): String = label
}

/**
 * The format fixtures of the parity tests. Binary fixtures are the committed ones, referenced in
 * place and never written; the ZIP and the unknown file are generated into the caller's directory.
 */
internal object ParityFixtures {
    val labels: List<String> = listOf("core Wasm", "component", "ELF", "Mach-O", "PE", "ZIP", "unknown")

    val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    private fun repoRoot(): Path {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null && !Files.exists(dir.resolve("settings.gradle.kts"))) dir = dir.parent
        return checkNotNull(dir) { "repository root not found from ${Path.of("").toAbsolutePath()}" }
    }

    private fun committed(relative: String): Path {
        val path = repoRoot().resolve(relative)
        check(Files.isRegularFile(path)) { "missing fixture $path" }
        return path
    }

    /** Deterministic pseudo-random bytes. */
    fun pseudoRandom(size: Int, seed: Int = 1234): ByteArray = Random(seed).nextBytes(size)

    fun create(dir: Path, label: String): Fixture = when (label) {
        "core Wasm" -> Fixture(label, committed("ui-driver-tests/testData/projects/hexana_wasm_project/hello.wasm"))
        // No tag section and no tag import, but an exported function with an exception surface: in process its
        // tableTabs has Exceptions, which the tag-based name probe does not advertise.
        "tagless Wasm" -> Fixture(label, committed("debugInfo/dwarf-fixtures/test-data/wasm32/dwarf-memvars.wasm"))
        "component" -> Fixture(label, committed("ui-driver-tests/testData/projects/hexana_wasm_project/hello_component.wasm"))
        "ELF" -> Fixture(label, committed("parsing/native-fixtures/test-data/elf/sample.elf"))
        "Mach-O" -> Fixture(label, committed("parsing/native-fixtures/test-data/macho/sample-arm64.o"))
        "PE" -> Fixture(label, committed("parsing/native-fixtures/test-data/pe/sample.exe"))
        "ZIP" -> Fixture(label, Files.write(dir.resolve("sample.zip"), zipBytes()))
        "unknown" -> Fixture(label, Files.write(dir.resolve("blob.bin"), ByteArray(2048) { (it * 31 + 7).toByte() }))
        else -> error("unknown fixture $label")
    }

    private fun zipBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("hello.txt"))
            zip.write("hello hello hello hello hello hello".repeat(20).encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("dir/data.bin"))
            zip.write(pseudoRandom(1024, seed = 7))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.write("Manifest-Version: 1.0\r\n\r\n".encodeToByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    /** Checks that [label]'s fixture really is the format its parity tests name. */
    fun assertKind(label: String, provider: BinaryProvider) {
        when (label) {
            "core Wasm", "tagless Wasm" -> assertIs<WasmBinaryProvider>(provider)
            "component" -> assertIs<WasmComponentBinaryProvider>(provider)
            "ELF" -> assertIs<ElfBinaryProvider>(provider)
            "Mach-O" -> assertIs<MachOBinaryProvider>(provider)
            "PE" -> assertIs<PeBinaryProvider>(provider)
            "ZIP" -> assertIs<ZipBinaryProvider>(provider)
            "unknown" -> assertEquals(GenericBinaryProvider::class, provider::class)
            else -> error("unknown fixture $label")
        }
    }

    fun deleteQuietly(dir: Path) {
        runCatching { dir.toFile().deleteRecursively() }
    }
}

/**
 * The provider a file gets in process, built the way the IntelliJ editor builds it, for the
 * parity tests to compare the server's answers with.
 */
internal class InProcessDocument(path: Path) {
    val fileName: String = path.fileName.toString()
    private val source: MappedFileBytes = MappedFileBytes.open(path)
    val fileSize: Long = source.size
    val provider: BinaryProvider = createBinaryProvider(
        bytes = source.window(0, minOf(fileSize, MAX_BINARY_WINDOW_BYTES.toLong()).toInt()),
        sourcePath = path.toString(),
        fileName = fileName,
        fileSize = fileSize,
        source = source,
    )

    init {
        assertTrue(fileSize > 0, "fixture $path is empty")
    }
}
