package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.ParityWire.assertFailed
import org.jetbrains.hexana.lsp.ParityWire.awaitDocumentChanged
import org.jetbrains.hexana.lsp.ParityWire.bytes
import org.jetbrains.hexana.lsp.ParityWire.read
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * No watcher event reaches the server (a missed event, a remote file system): the `stat` check at the
 * start of each request catches the change. The request fails with fileChanged and the server still
 * sends `hexana/documentChanged`.
 */
class ModifiedWithoutWatcherEventTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-stat")
    private val oldContent = ParityFixtures.pseudoRandom(8192, seed = 1)

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun renameOver(target: Path, content: ByteArray, modified: FileTime? = null) {
        val staged = Files.write(dir.resolve("${target.fileName}.staged"), content)
        if (modified != null) Files.setLastModifiedTime(staged, modified)
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE)
    }

    @Test
    fun `a rename over to a different size is caught by the stat check`() {
        if (ParityFixtures.isWindows) return // an open mapping blocks the rename on Windows
        val file = Files.write(dir.resolve("app.bin"), oldContent)
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            assertContentEquals(oldContent.copyOf(16), bytes(read(client, docId, 0, 16)))

            renameOver(file, ParityFixtures.pseudoRandom(9000, seed = 2))

            assertFailed(read(client, docId, 0, 16), "fileChanged")
            assertEquals("modified", awaitDocumentChanged(client, docId))
            assertEquals(0, client.server.openMappingCount())
            assertFailed(read(client, docId, 0, 16), "fileChanged")

            val reopened = client.open(file.toString())
            assertEquals(9000L, reopened.wireLong("fileSize"))
        }
    }

    @Test
    fun `an in-place rewrite of the same size with a newer time is caught by the stat check`() {
        val file = Files.write(dir.resolve("app.bin"), oldContent)
        val before = Files.getLastModifiedTime(file)
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")

            Files.write(file, ParityFixtures.pseudoRandom(oldContent.size, seed = 3))
            Files.setLastModifiedTime(file, FileTime.fromMillis(before.toMillis() + 10_000))

            assertFailed(client.docRequest("hexana/structure", docId, 60_000), "fileChanged")
            assertEquals("modified", awaitDocumentChanged(client, docId))
        }
    }

    @Test
    fun `a rename over with the same size and time is caught by the file key`() {
        // Java has no file key on Windows, and the rename is refused there anyway.
        if (ParityFixtures.isWindows) return
        val file = Files.write(dir.resolve("app.bin"), oldContent)
        val before = Files.getLastModifiedTime(file)
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")

            renameOver(file, ParityFixtures.pseudoRandom(oldContent.size, seed = 4), modified = before)
            assertEquals(oldContent.size.toLong(), Files.size(file))
            assertEquals(before, Files.getLastModifiedTime(file))

            assertFailed(read(client, docId, 0, 16), "fileChanged")
            assertEquals("modified", awaitDocumentChanged(client, docId))
        }
    }

    @Test
    fun `an untouched file is never reported`() {
        val file = Files.write(dir.resolve("app.bin"), oldContent)
        startServer().use { client ->
            val docId = client.open(file.toString()).wireStr("docId")
            repeat(5) { assertContentEquals(oldContent.copyOf(16), bytes(read(client, docId, 0, 16))) }
            assertEquals(1, client.server.openMappingCount())
        }
    }
}
