package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** `hexana/open` on a file that cannot be read: the reply names the reason, not just the path. */
class OpenFailureTest {
    private val dir: Path = Files.createTempDirectory("hexana-lsp-open-failure")

    @AfterTest
    fun cleanUp() = ParityFixtures.deleteQuietly(dir)

    private fun open(client: LspTestClient, file: Path): RpcError =
        client.call("hexana/open", buildJsonObject { put("path", file.toString()) }).err()

    @Test
    fun `an unreadable file is reported as permission denied, without its path`() {
        if (ParityFixtures.isWindows) return
        val file = Files.write(dir.resolve("locked.bin"), ByteArray(64))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"))
        // A process that may read anyway (root) cannot produce the failure.
        if (Files.isReadable(file)) return
        startServer().use { client ->
            val error = open(client, file)
            assertEquals(-32803, error.code)
            assertEquals("ioError", error.kind)
            assertEquals("Permission denied", error.message)
            assertFalse(error.message.contains(file.toString()))
        }
    }

    @Test
    fun `a missing file is reported as gone`() {
        startServer().use { client ->
            val error = open(client, dir.resolve("missing.bin"))
            assertEquals("fileGone", error.kind)
        }
    }

    @Test
    fun `a directory is reported with a reason, not its path`() {
        startServer().use { client ->
            val error = open(client, dir)
            assertEquals("ioError", error.kind)
            assertFalse(error.message.contains(dir.toString()), "message was: ${error.message}")
            assertFalse(error.message.isBlank())
        }
    }
}
