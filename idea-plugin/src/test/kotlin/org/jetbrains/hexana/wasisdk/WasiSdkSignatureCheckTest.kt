package org.jetbrains.hexana.wasisdk

import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.UsefulTestCase
import com.intellij.util.system.CpuArch
import org.jetbrains.hexana.shared.WasiSdkReleases
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Measures where the broken signature of the LLDB of wasi-sdk 35.0 comes from: the published archive or our unpacking.
 *
 * Runs only on macOS arm64 and only if the archive was downloaded to `build/wasi-sdk-check/archive`, with the GitHub
 * release record beside it as `release-35.json`. The same files of 33.0 are the control. Everything goes into
 * `build/wasi-sdk-check/report.txt`. A signature that is broken in both trees is a result, not a failure.
 */
class WasiSdkSignatureCheckTest : UsefulTestCase() {

    fun testOurUnpackingGivesTheFilesOfTheArchive() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "debugInfo/dwarf-fixtures").isDirectory } ?: return
        val folder = File(root, "build/wasi-sdk-check")
        if (!SystemInfo.isMac || !CpuArch.isArm64() || !archive(folder, 35).isFile) {
            println("Skipped: needs macOS arm64 and ${archive(folder, 35)}")
            return
        }

        val report = StringBuilder()
        val failures = mutableListOf<String>()
        for (version in listOf(33, 35)) {
            if (archive(folder, version).isFile) {
                measure(folder, version, report, failures)
            } else {
                report.appendLine("wasi-sdk $version.0: no archive, not measured").appendLine()
            }
        }
        failures.forEach { report.appendLine("FAILED: $it") }
        File(folder, "report.txt").writeText(report.toString())
        println(report)

        assertEmpty(failures)
    }

    private fun measure(folder: File, version: Int, report: StringBuilder, failures: MutableList<String>) {
        val archive = archive(folder, version)
        report.appendLine("== wasi-sdk $version.0: ${archive.name}, ${archive.length()} bytes")

        val actual = sha256(archive.toPath())
        val published = publishedDigest(File(folder, "archive/release-$version.json"), archive.name)
        report.appendLine("sha256 of the archive:  $actual")
        report.appendLine("digest of the release: ${published ?: "none"}")
        if (published == null) failures += "wasi-sdk $version.0: the release record has no digest of the archive"
        if (published != null && !published.equals(actual, ignoreCase = true)) {
            failures += "wasi-sdk $version.0: the archive does not match the digest of its release"
        }

        val topDir = WasiSdkReleases.archiveTopLevelDir(version, "macos", "arm64")
        val byTar = Files.createTempDirectory(folder.toPath(), "tar-$version-")
        val byUs = Files.createTempDirectory(folder.toPath(), "hexana-$version-")
        try {
            val tar = run("/usr/bin/tar", "-xzf", archive.path, "-C", byTar.toString())
            check(tar.exitCode == 0) { "tar: $tar" }
            WasiSdkInstaller.unpack(archive.toPath(), topDir, byUs)

            val expected = entries(byTar.resolve(topDir))
            val unpacked = entries(byUs)
            val different = (expected.keys + unpacked.keys).filter { expected[it] != unpacked[it] }.sorted()
            report.appendLine("entries: tar ${expected.size}, hexana ${unpacked.size}, different ${different.size}")
            different.take(20).forEach { report.appendLine("  $it: tar ${expected[it]}, hexana ${unpacked[it]}") }
            if (different.isNotEmpty()) failures += "wasi-sdk $version.0: ${different.size} entries differ from those of tar"

            val goodWithTar = signatureIsGood("tar", byTar.resolve(topDir).resolve("bin/lldb"), report)
            val goodWithUs = signatureIsGood("hexana", byUs.resolve("bin/lldb"), report)
            val row = when {
                different.isEmpty() && !goodWithTar && !goodWithUs -> "A: the published archive is broken"
                goodWithTar && !goodWithUs -> "B: our unpacking breaks the signature"
                different.isEmpty() && goodWithTar && goodWithUs -> "C: neither the archive nor our unpacking"
                else -> "D: no conclusion"
            }
            report.appendLine("row $row").appendLine()
        } finally {
            byTar.toFile().deleteRecursively()
            byUs.toFile().deleteRecursively()
        }
    }

    private fun signatureIsGood(name: String, lldb: Path, report: StringBuilder): Boolean {
        report.appendLine("bin/lldb by $name, sha256 ${sha256(lldb)}")
        val signature = run("/usr/bin/codesign", "-v", lldb.toString())
        report.appendLine("  codesign -v: $signature")
        report.appendLine("  codesign -dvv: ${run("/usr/bin/codesign", "-dvv", lldb.toString())}")
        report.appendLine("  --version: ${run(lldb.toString(), "--version")}")
        return signature.exitCode == 0
    }

    /** Relative path to what has to be equal: the target of a link, else the kind, the permissions and the content. */
    private fun entries(tree: Path): Map<String, String> = Files.walk(tree).use { paths ->
        paths.filter { it != tree }.toList().associate { path ->
            val permissions = { PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)) }
            tree.relativize(path).toString() to when {
                Files.isSymbolicLink(path) -> "link to ${Files.readSymbolicLink(path)}"
                Files.isDirectory(path) -> "folder"
                else -> "${permissions()} ${sha256(path)}"
            }
        }
    }

    private fun archive(folder: File, version: Int) = File(folder, "archive/wasi-sdk-$version.0-arm64-macos.tar.gz")

    private fun publishedDigest(record: File, asset: String): String? {
        if (!record.isFile) return null
        val digest = JsonParser.parseString(record.readText()).asJsonObject.getAsJsonArray("assets")
            .map { it.asJsonObject }
            .firstOrNull { it.get("name").asString == asset }
            ?.get("digest")?.takeIf { !it.isJsonNull }?.asString
        return digest?.let(WasiSdkReleases::parseSha256Digest)
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { stream ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private data class Result(val exitCode: Int?, val output: String) {
        override fun toString(): String = "exit code ${exitCode ?: "none, timed out"}, output: ${output.ifEmpty { "none" }}"
    }

    private fun run(vararg command: String): Result {
        val output = Files.createTempFile("wasi-sdk-check", ".txt")
        try {
            val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(output.toFile()).start()
            val ended = process.waitFor(5, TimeUnit.MINUTES)
            if (!ended) process.destroyForcibly().waitFor()
            return Result(if (ended) process.exitValue() else null, Files.readString(output).trim())
        } finally {
            Files.delete(output)
        }
    }
}
