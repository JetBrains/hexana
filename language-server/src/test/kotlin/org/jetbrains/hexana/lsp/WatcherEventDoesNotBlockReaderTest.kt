package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.timed
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A `workspace/didChangeWatchedFiles` event releases the mapping of the changed document. That release may be slow
 * (closing a shared arena waits for readers), so it must not run on the thread that reads the protocol: every other
 * request would queue behind it.
 */
class WatcherEventDoesNotBlockReaderTest {
    @Test
    fun `a slow mapping release after a watcher event does not hold up requests for another document`() {
        LspTempDir().use { dir ->
            val changed = dir.patternFile("changed.bin")
            val other = dir.patternFile("other.bin")
            val firstRelease = AtomicBoolean(true)
            val config = testConfig(onMappingReleased = { if (firstRelease.getAndSet(false)) Thread.sleep(SLOW_RELEASE_MS) })
            startServer(config).use { client ->
                val changedId = client.openDoc(changed)
                val otherId = client.openDoc(other)
                client.readRange(otherId, 0, 16).ok()

                Files.write(changed, LspTestSupport.patternBytes(8_192))
                ParityWire.notifyWatched(client, changed, type = 2)

                val (reply, millis) = timed { client.readRange(otherId, 0, 16, timeoutMs = 10_000) }
                reply.ok()
                assertTrue(millis < 1_000, "a readRange behind the watcher event took $millis ms (release sleeps $SLOW_RELEASE_MS ms)")

                assertEquals("modified", ParityWire.awaitDocumentChanged(client, changedId, timeoutMs = 10_000))
            }
        }
    }

    private companion object {
        const val SLOW_RELEASE_MS = 3_000L
    }
}
