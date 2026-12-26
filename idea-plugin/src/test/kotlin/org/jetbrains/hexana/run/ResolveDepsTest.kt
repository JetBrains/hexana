package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.testFramework.PlatformTestUtil
import org.jetbrains.hexana.nativebin.JVM_FILE_SYSTEM
import org.jetbrains.hexana.toCommonByteBuffer
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

/** The dependencies at the start of the process: the files stored in the configuration, then a new search. */
class ResolveDepsTest : RunNeighbourTestCase() {

    // Nothing stored: search.

    fun testNothingStoredFindsTheProvider() {
        write("a-broken.wasm", brokenExport)
        write("provider.wasm", providerOfF)

        assertEquals(mapOf("f" to "provider.wasm"), resolvedFor(configurationFor(main())))
        assertNoNotifications()
    }

    fun testNothingStoredAndNoProviderWarns() {
        write("broken.wasm", brokenExport)

        assertEquals(emptyMap<String, String>(), resolvedFor(configurationFor(main())))
        assertSkippedFileWarning(main = "c.wasm", import = "f", file = "broken.wasm")
    }

    fun testOpenImportWithoutSkippedFileIsSilent() {
        assertEquals(emptyMap<String, String>(), resolvedFor(configurationFor(main())))
        assertNoNotifications()
    }

    fun testNothingStoredAndUnreadableOwnImportsFail() {
        val configuration = configurationFor(write("R.wasm", brokenImport))
        try {
            resolvedFor(configuration)
        } catch (e: ExecutionException) {
            assertEquals("The imports of R.wasm could not be read. See the Problems tab in the Hexana editor.", e.message)
            return
        }
        fail("the start must fail")
    }

    // Stored files that can be used.

    /** The stored file is outside the searched folder, so only the configuration knows it. */
    fun testUsableStoredFilesAreReturned() {
        write("broken.wasm", brokenExport)
        write("provider.wasm", providerOfF)

        assertEquals(mapOf("f" to "stored.wasm"), resolvedFor(configurationFor(main(), mapOf("f" to stored(providerOfF)))))
        assertNoNotifications()
    }

    fun testGapInAStoredProviderIsSearched() {
        write("a-broken.wasm", brokenExport)
        write("g.wasm", providerOfG)

        assertEquals(
            mapOf("f" to "stored.wasm", "g" to "g.wasm"),
            resolvedFor(configurationFor(main(), mapOf("f" to stored(providerOfFNeedingG)))),
        )
        assertNoNotifications()
    }

    fun testGapInAStoredProviderIsReported() {
        write("broken.wasm", brokenExport)

        assertEquals(mapOf("f" to "stored.wasm"), resolvedFor(configurationFor(main(), mapOf("f" to stored(providerOfFNeedingG)))))
        assertSkippedFileWarning(main = "c.wasm", import = "g", file = "broken.wasm")
    }

    fun testStoredCoreModuleIsUsable() {
        val configuration = configurationFor(write("core.wasm", coreConsumerOfF), mapOf("f" to stored(coreModule)))

        assertEquals(mapOf("f" to "stored.wasm"), resolvedFor(configuration))
        assertNoNotifications()
    }

    /** A start that works today. */
    fun testUnreadableOwnImportsUseTheStoredFiles() {
        val configuration = configurationFor(write("R.wasm", brokenImport), mapOf("f" to stored(providerOfF)))

        assertEquals(mapOf("f" to "stored.wasm"), resolvedFor(configuration))
        assertNoNotifications()
    }

    // Stored files that cannot be used: broken, cut off, deleted.

    fun testUnusableStoredFileIsReplaced() {
        val provider = write("provider.wasm", providerOfF)
        for (content in listOf(brokenExport, halfCopiedProvider, null)) {
            val stored = write("a-stored.wasm", content ?: byteArrayOf())
            if (content == null) assertTrue(stored.delete())

            assertEquals(mapOf("f" to provider.name), resolvedFor(configurationFor(main(), mapOf("f" to stored))))
            assertNoNotifications()
        }
    }

    fun testBrokenStoredFileIsReported() = assertUnusableStoredFileIsReported(brokenExport)

    fun testHalfCopiedStoredFileIsReported() = assertUnusableStoredFileIsReported(halfCopiedProvider)

    fun testDeletedStoredFileIsReported() = assertUnusableStoredFileIsReported(null)

    private fun assertUnusableStoredFileIsReported(content: ByteArray?) {
        val stored = write("stored.wasm", content ?: byteArrayOf())
        if (content == null) assertTrue(stored.delete())

        assertEquals(emptyMap<String, String>(), resolvedFor(configurationFor(main(), mapOf("f" to stored))))
        assertSkippedFileWarning(main = "c.wasm", import = "f", file = "stored.wasm")
    }

    // Files without read permission.

    fun testFileSystemGivesNullForWhatItCannotRead() {
        assertNull("folder", JVM_FILE_SYSTEM.readFile(folder.path))
        assertNull("missing file", JVM_FILE_SYSTEM.readFile(File(folder, "missing.wasm").path))
        val closed = closedFile() ?: return
        assertNull("no permission", JVM_FILE_SYSTEM.readFile(closed.path))
    }

    fun testClosedNeighbourIsSkipped() {
        val closed = closedFile() ?: return
        val main = virtualFile(main())

        val withoutProvider = WasmDependencyResolver.resolveDependencies(main.toCommonByteBuffer()!!, project, excludeFile = main)
        assertEquals(emptyMap<String, String>(), withoutProvider.resolved)
        assertEquals(listOf("f"), withoutProvider.openImports)
        assertEquals(listOf(closed.name), withoutProvider.skippedFiles.map { File(it).name })

        val provider = write("provider.wasm", providerOfF)
        val search = WasmDependencyResolver.resolveDependencies(main.toCommonByteBuffer()!!, project, excludeFile = main)
        assertEquals(setOf("f"), search.resolved.keys)
        assertEquals(provider.name, File(search.resolved.getValue("f")).name)
        assertEquals(emptyList<String>(), search.skippedFiles)
    }

    /** Null, after a line in the output, where this user can read every file (root) or the system has no such right (Windows). */
    private fun closedFile(): File? {
        val file = write("closed.wasm", providerOfF)
        file.setReadable(false)
        if (!file.canRead()) return file
        println("Skipped: this user can read ${file.name} although it has no read permission")
        return null
    }

    // Threads and cancellation.

    fun testSearchFromTheUiThreadRunsInTheBackground() {
        fillFolder()
        val configuration = configurationFor(main())
        val uiThread = Thread.currentThread()
        assertTrue(ApplicationManager.getApplication().isDispatchThread)

        val threads = threadsOfScan { resolvedFor(configuration) }

        assertFalse("the scan was not seen, the folder is too small", threads.isEmpty())
        assertFalse("the scan ran on the UI thread", uiThread in threads)
    }

    fun testSearchFromABackgroundThreadStaysThere() {
        fillFolder()
        val configuration = configurationFor(main())
        val caller = AtomicReference<Thread>()

        val threads = threadsOfScan {
            inBackground {
                caller.set(Thread.currentThread())
                ProgressManager.getInstance().runProcess({ resolvedFor(configuration) }, EmptyProgressIndicator())
            }
        }

        assertEquals(setOf(caller.get()), threads)
    }

    fun testCancelledSearchEndsWithCancellation() {
        fillFolder()
        val configuration = configurationFor(main())
        val indicator = EmptyProgressIndicator()

        val failure = inBackground {
            val watcher = Thread {
                while (threadsInScan().isEmpty()) if (Thread.currentThread().isInterrupted) return@Thread
                indicator.cancel()
            }
            watcher.start()
            try {
                ProgressManager.getInstance().runProcess({ resolvedFor(configuration) }, indicator)
                null
            } catch (e: ProcessCanceledException) {
                e
            } finally {
                watcher.interrupt()
                watcher.join()
            }
        }

        assertNotNull("the search went on after the cancel", failure)
        assertNoNotifications()
    }

    private fun <T> inBackground(action: () -> T): T {
        val future: Future<T> = ApplicationManager.getApplication().executeOnPooledThread(Callable { action() })
        PlatformTestUtil.waitWithEventsDispatching("the background work did not end", { future.isDone }, 60)
        return future.get()
    }

    private fun main(): File = write("c.wasm", consumerOfF)

    /** A file in a folder that the search does not visit. */
    private fun stored(content: ByteArray): File = write("target/stored.wasm", content)
}
