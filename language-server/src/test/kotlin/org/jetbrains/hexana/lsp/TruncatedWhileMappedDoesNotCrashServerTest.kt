package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.ParityWire.assertFailed
import org.jetbrains.hexana.lsp.ParityWire.awaitDocumentChanged
import org.jetbrains.hexana.lsp.ParityWire.bytes
import org.jetbrains.hexana.lsp.ParityWire.read
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A file truncated in place while mapped. Touching a mapped page past the new end raises SIGBUS, which
 * the JVM turns into `InternalError` for mapped-segment access; the server must answer fileChanged and
 * keep running. Windows refuses to truncate a mapped file, so these tests do nothing there.
 */
class TruncatedWhileMappedDoesNotCrashServerTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-truncate")
    private val size = 256 * 1024
    private val content = ParityFixtures.pseudoRandom(size, seed = 9)

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun truncateToHalf(file: Path) {
        RandomAccessFile(file.toFile(), "rw").use { it.setLength(size / 2L) }
    }

    @Test
    fun `a read past the new end is fileChanged by the stat check`() {
        if (ParityFixtures.isWindows) return // a mapped file cannot be truncated on Windows
        val file = Files.write(dir.resolve("big.bin"), content)
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertContentEquals(content.copyOf(16), bytes(read(client, docId, 0, 16)))

            truncateToHalf(file)

            assertFailed(read(client, docId, size / 2L + 100, 4096), "fileChanged")
            assertFailed(read(client, docId, 0, 16), "fileChanged")
            assertEquals("truncated", awaitDocumentChanged(client, docId))
            assertFalse(client.exitCode.isDone, "the server is still running")
        }
    }

    @Test
    fun `with the stat check bypassed the fault becomes fileChanged and the server survives`() {
        if (ParityFixtures.isWindows) return // a mapped file cannot be truncated on Windows
        val file = Files.write(dir.resolve("big.bin"), content)
        val other = Files.write(dir.resolve("other.bin"), ParityFixtures.pseudoRandom(4096, seed = 5))
        // The stat bypass is a constructor parameter (ServerConfig.checkFileOnEachRequest), not one of the seven
        // HEXANA_LSP_TEST_HOOKS keys, so the hook surface stays as documented.
        startServer(testConfig(checkFileOnEachRequest = false)).use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertContentEquals(content.copyOf(16), bytes(read(client, docId, 0, 16)))

            truncateToHalf(file)

            // Pages past the new end have no file behind them: touching one is a hardware fault.
            assertFailed(read(client, docId, size / 2L + 100, 4096), "fileChanged")
            assertFailed(read(client, docId, size - 4096L, 4096), "fileChanged")
            assertFalse(client.exitCode.isDone, "the fault did not stop the server")

            // The server still serves another document.
            val otherId = client.open(other.toString()).wireStr("docId")
            assertContentEquals(ParityFixtures.pseudoRandom(4096, seed = 5).copyOf(32), bytes(read(client, otherId, 0, 32)))
        }
    }
}
