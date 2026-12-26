package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.PsiLocation
import com.intellij.execution.RunManager
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.RunConfigurationProducer
import com.intellij.notification.NotificationType
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.impl.CoreProgressManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.PlatformTestUtil
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** The start of a file, from the Run dialog to the launch of the runtime, next to files that cannot be read. */
class RunNextToUnreadableFileTest : RunNeighbourTestCase() {

    fun testBrokenNeighbourDoesNotStopTheStart() {
        write("broken.wasm", brokenExport)
        runFromDialog(write("c.wasm", consumerOfF))

        waitForStart()
        // The message belongs to the process start, otherwise it would appear twice.
        assertNoNotifications()
    }

    /**
     * The first process start uses the search of the dialog, so it still warns although a provider has appeared.
     * A rerun with the same environment searches again and finds it.
     */
    fun testDialogSearchIsUsedForOneStartOnly() {
        write("broken.wasm", brokenExport)
        val configuration = runFromDialog(write("c.wasm", consumerOfF)).configuration as WasmRunConfiguration
        val environment = waitForStart()
        write("provider.wasm", providerOfF)

        failingStart(configuration, environment)
        assertSkippedFileWarning(main = "c.wasm", import = "f", file = "broken.wasm")

        // The found provider is composed if a tool is installed, which may add a message about the composition.
        failingStart(configuration, environment)
        assertEquals(1, notifications.count { it.title.startsWith("Unresolved") })
    }

    fun testUnreadableOwnImportsAreReported() {
        runFromDialog(write("R.wasm", brokenImport))

        waitForNotification()
        assertNotification(NotificationType.ERROR, "Cannot run R.wasm", reasonOwnImports("R.wasm"))
        assertEquals(0, runner.environments.size)
    }

    fun testDeletedFileIsReported() {
        val main = write("c.wasm", consumerOfF)
        val file = virtualFile(main)
        assertTrue(main.delete())
        runWasmConfiguration(project, file, "", "", "", WasmEngine.WASMTIME)

        waitForNotification()
        assertNotification(
            NotificationType.ERROR,
            "Cannot run c.wasm",
            "The file could not be read. Check that it exists and that you have access to it.",
        )
        assertEquals(0, runner.environments.size)
    }

    fun testNamesAreEscapedInTheErrorBalloon() {
        val name = if (SystemInfo.isWindows) "a&b.wasm" else "a&b<c.wasm"
        runFromDialog(write(name, brokenImport))

        waitForNotification()
        val escaped = name.replace("&", "&amp;").replace("<", "&lt;")
        assertNotification(NotificationType.ERROR, "Cannot run $escaped", reasonOwnImports(escaped))
    }

    fun testNamesAreEscapedInTheWarning() {
        val main = if (SystemInfo.isWindows) "a&b.wasm" else "a&b<c.wasm"
        write("x&y.wasm", brokenExport)
        resolvedFor(configurationFor(write(main, consumerOfF)))

        val escaped = main.replace("&", "&amp;").replace("<", "&lt;")
        val notification = notifications.single()
        assertEquals("Unresolved dependencies for $escaped", notification.title)
        assertTrue(notification.content, notification.content.contains("completely: x&amp;y.wasm."))
    }

    fun testCompositionFailureIsShownWithTheReason() {
        val error = "Could not compose the component with wac: failed to connect <root> & <dep>."
        notifyCompositionFailed(project, error)

        assertNotification(
            NotificationType.WARNING,
            "Component composition failed",
            "Could not compose the component with wac: failed to connect &lt;root&gt; &amp; &lt;dep&gt;. " +
                "Running the original file.",
        )
    }

    // The process start: whatever fails there, the platform must get an ExecutionException to show.

    fun testProcessStartReportsUnreadableOwnImports() {
        val configuration = configurationFor(write("R.wasm", brokenImport))

        val failure = failingStart(configuration, environmentFor(configuration))
        assertEquals(reasonOwnImports("R.wasm"), failure.message)
        assertNotNull("the cause must reach the log", failure.cause)
    }

    fun testCoreModuleStartsNextToABrokenFileWithoutAMessage() {
        val broken = write("broken.wasm", brokenExport)
        val main = write("core.wasm", coreConsumerOfF)

        for (stored in listOf(emptyMap(), mapOf("f" to broken))) {
            val configuration = configurationFor(main, stored)
            assertEquals(emptyMap<String, String>(), resolvedFor(configuration))
            assertTrue(failingStart(configuration, environmentFor(configuration)).message.orEmpty().contains("wasmtime"))
        }
        assertNoNotifications()
    }

    fun testReportingFailuresKeepsExecutionExceptionAndCancellation() {
        val execution = ExecutionException("no such program")
        assertSame(execution, thrownBy { reportingFailures { throw execution } })
        val cancellation = ProcessCanceledException()
        assertSame(cancellation, thrownBy { reportingFailures { throw cancellation } })
        assertEquals("result", reportingFailures { "result" })
    }

    fun testReportingFailuresGivesOtherExceptionsAReason() {
        val withMessage = IllegalStateException("port is in use")
        val reported = thrownBy { reportingFailures { throw withMessage } }
        assertInstanceOf(reported, ExecutionException::class.java)
        assertEquals("port is in use", reported.message)
        assertSame(withMessage, reported.cause)

        val fallback = Regex("Unexpected error: (java\\.lang\\.)?IllegalStateException\\. See the IDE log for details\\.")
        for (silent in listOf(IllegalStateException(), IllegalStateException(" "))) {
            val reason = thrownBy { reportingFailures { throw silent } }.message.orEmpty()
            assertEquals(failureReason(silent), reason)
            assertTrue(reason, fallback.matches(reason))
        }
    }

    // The toolbar and the context menu ask the producer for a configuration.

    fun testProducerOffersRunNextToABrokenFile() {
        for ((name, content) in listOf("E.wasm" to brokenExport, "U.wasm" to unknownExportSort)) {
            val broken = write(name, content)
            val file = virtualFile(write("c.wasm", consumerOfF))
            val psiFile = checkNotNull(psiManager.findFile(file)) { "no PSI for $file" }
            val context = ConfigurationContext.createEmptyContextForLocation(PsiLocation.fromPsiElement(psiFile)!!)
            val created = RunConfigurationProducer.getInstance(WasmRunConfigurationProducer::class.java)
                .createConfigurationFromContext(context)

            assertEquals("next to $name", "c", created?.configuration?.name)
            assertTrue(broken.delete())
        }
        assertNoNotifications()
    }

    fun testCancelledSearchStartsNothing() {
        fillFolder()
        val main = write("c.wasm", consumerOfF)
        virtualFile(main)
        val cancelled = AtomicBoolean()
        val finished = AtomicBoolean()
        val watcher = Thread {
            while (!cancelled.get() && !finished.get()) {
                if (threadsInScan().isEmpty()) continue
                val indicators = CoreProgressManager.getCurrentIndicators()
                indicators.forEach { it.cancel() }
                if (indicators.isNotEmpty()) cancelled.set(true)
            }
        }
        watcher.start()
        try {
            runFromDialog(main)
            PlatformTestUtil.waitWithEventsDispatching("the scan was not seen", { cancelled.get() }, 20)
            PlatformTestUtil.waitWithEventsDispatching("the scan did not end", { threadsInScan().isEmpty() }, 20)
        } finally {
            finished.set(true)
            watcher.join()
        }

        assertNoNotifications() // dispatches the events that would start it
        assertEquals(0, runner.environments.size)
        assertNull(RunManager.getInstance(project).selectedConfiguration)
    }

    /** Only the export `u`, with the unknown sort byte `07`. */
    private val unknownExportSort = bytes("00 61 73 6d 0d 00 01 00 0b 07 01 00 01 75 07 00 00")

    private fun reasonOwnImports(file: String) =
        "The imports of $file could not be read. See the Problems tab in the Hexana editor."

    private fun waitForNotification() =
        PlatformTestUtil.waitWithEventsDispatching("no notification", { notifications.isNotEmpty() }, 10)

    private fun thrownBy(action: () -> Unit): Throwable {
        try {
            action()
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            return e
        }
        throw AssertionError("nothing was thrown")
    }
}
