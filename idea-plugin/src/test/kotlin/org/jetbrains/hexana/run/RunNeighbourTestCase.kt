package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.toCommonByteBuffer
import org.jetbrains.hexana.ui.PartialComponentSamples
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A started file in a real folder with other `.wasm` files. The folder has a `package.json`, so it is the root of the
 * search. Start requests and Hexana's notifications are recorded; no process is ever started.
 */
abstract class RunNeighbourTestCase : BasePlatformTestCase() {

    protected lateinit var folder: File
    protected lateinit var runner: RecordingRunner
    private val allNotifications = CopyOnWriteArrayList<Notification>()

    /** Hexana's own notifications; the platform may show others. */
    protected val notifications: List<Notification>
        get() {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            return allNotifications.filter { it.groupId == "hexana" }
        }

    /** A component that only exports `f`. */
    protected val providerOfF = component("0b 07 01 00 01 66 05 00 00")

    /** A component with the function import `g` that exports it as `f`. */
    protected val providerOfFNeedingG = component("07 05 01 40 00 01 00 0a 06 01 00 01 67 01 00 0b 07 01 00 01 66 01 00 00")

    /** A component that only exports `g`. */
    protected val providerOfG = component("0b 07 01 00 01 67 05 00 00")

    /** [providerOfF], cut inside its export section. */
    protected val halfCopiedProvider = providerOfF.copyOf(providerOfF.size - 3)

    /** Imports the function `f`, exports `wasi:cli/run@0.2.0`. */
    protected val consumerOfF = PartialComponentSamples.RUN_READABLE

    /** Its only import cannot be read. */
    protected val brokenImport = PartialComponentSamples.RUN_WITH_BROKEN_IMPORT

    /** Its second export cannot be read. */
    protected val brokenExport = PartialComponentSamples.EXPORTS

    /** An empty core module. */
    protected val coreModule = bytes("00 61 73 6d 01 00 00 00")

    /** A core module with the function import `f`.`x`. */
    protected val coreConsumerOfF = bytes("00 61 73 6d 01 00 00 00 01 04 01 60 00 00 02 07 01 01 66 01 78 00 00")

    override fun setUp() {
        super.setUp()
        folder = FileUtil.createTempDirectory("wasm-run-", null)
        write("package.json", "{}".toByteArray())
        runner = RecordingRunner()
        ExtensionTestUtil.maskExtensions(ProgramRunner.PROGRAM_RUNNER_EP, listOf<ProgramRunner<*>>(runner), testRootDisposable)
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                allNotifications += notification
            }
        })
        RunManager.getInstance(project).selectedConfiguration = null
    }

    override fun tearDown() {
        try {
            val runManager = RunManager.getInstance(project)
            runManager.allSettings.filter { it.configuration is WasmRunConfiguration }.forEach(runManager::removeConfiguration)
            FileUtil.delete(folder)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    protected fun write(name: String, content: ByteArray): File =
        File(folder, name).apply {
            parentFile.mkdirs()
            writeBytes(content)
        }

    protected fun virtualFile(file: File): VirtualFile =
        checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)) { "no virtual file for $file" }

    /** What the Run dialog of the editor does after the user confirms it. */
    protected fun runFromDialog(main: File): RunnerAndConfigurationSettings =
        runWasmConfiguration(project, virtualFile(main), "", "", "", WasmEngine.WASMTIME)

    protected fun waitForStart(): ExecutionEnvironment {
        PlatformTestUtil.waitWithEventsDispatching("the start was not requested", { runner.environments.isNotEmpty() }, 10)
        return runner.environments.single()
    }

    /** A configuration as the toolbar starts it, with the [stored] dependencies. */
    protected fun configurationFor(main: File, stored: Map<String, File> = emptyMap()): WasmRunConfiguration {
        val factory = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
            .configurationFactories.first { it is WasmConfigurationFactory }
        return (RunManager.getInstance(project).createConfiguration(main.name, factory).configuration as WasmRunConfiguration).apply {
            engine = WasmEngine.WASMTIME
            wasmFilePath = FileUtil.toSystemIndependentName(main.path)
            wasmtimePath = MISSING_WASMTIME
            dependencies = stored.map { (name, file) -> "$name=${FileUtil.toSystemIndependentName(file.path)}" }
        }
    }

    /** The dependencies for a start without a handed-over search, as import name to file name. */
    protected fun resolvedFor(configuration: WasmRunConfiguration): Map<String, String> =
        resolveDeps(configuration, File(configuration.wasmFilePath).toCommonByteBuffer(), project)
            .mapValues { (_, path) -> File(path).name }

    /**
     * Goes through the start up to the launch of `wasmtime`, which fails because the program does not exist.
     * Returns the failure.
     */
    protected fun failingStart(configuration: WasmRunConfiguration, environment: ExecutionEnvironment): ExecutionException {
        configuration.wasmtimePath = MISSING_WASMTIME
        try {
            val state = checkNotNull(configuration.getState(environment.executor, environment))
            state.execute(environment.executor, runner)
        } catch (e: ExecutionException) {
            return e
        }
        throw AssertionError("the start must fail, there is no $MISSING_WASMTIME")
    }

    protected fun environmentFor(configuration: WasmRunConfiguration): ExecutionEnvironment =
        ExecutionEnvironment(DefaultRunExecutor.getRunExecutorInstance(), runner, settingsOf(configuration), project)

    private fun settingsOf(configuration: WasmRunConfiguration): RunnerAndConfigurationSettings =
        RunManager.getInstance(project).createConfiguration(configuration, checkNotNull(configuration.factory))

    protected fun assertNoNotifications() = assertEquals(emptyList<String>(), notifications.map { "${it.title}: ${it.content}" })

    /** Exactly one notification of Hexana, with this type and these texts. */
    protected fun assertNotification(type: NotificationType, title: String, content: String) {
        assertEquals(listOf(title to content), notifications.map { it.title to it.content })
        assertEquals(type, notifications.single().type)
    }

    /** The skipped-files warning for one import and one file. */
    protected fun assertSkippedFileWarning(main: String, import: String, file: String) = assertNotification(
        NotificationType.WARNING,
        "Unresolved dependencies for $main",
        "No component was found that exports '$import'. Skipped because it could not be read completely: $file. " +
            "Starting without this import.",
    )

    /**
     * Runs [action] and returns the threads that were seen inside the shared folder scan. Fill the folder with
     * [fillFolder] first, so that the scan lasts long enough.
     */
    protected fun threadsOfScan(action: () -> Unit): Set<Thread> {
        val seen = mutableSetOf<Thread>()
        val sampler = Thread {
            while (!Thread.currentThread().isInterrupted) seen += threadsInScan()
        }
        sampler.start()
        try {
            action()
        } finally {
            sampler.interrupt()
            sampler.join()
        }
        return seen
    }

    protected fun threadsInScan(): Set<Thread> =
        Thread.getAllStackTraces().filterValues { stack -> stack.any { it.className == SHARED_RESOLVER } }.keys

    /** Enough files for a scan that takes much longer than one stack sample. None of them is a provider. */
    protected fun fillFolder() {
        repeat(3_000) { write("many/${it / 500}/$it.wasm", providerOfG) }
    }

    private fun component(hex: String): ByteArray = bytes("00 61 73 6d 0d 00 01 00 $hex")

    protected fun bytes(hex: String): ByteArray = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /** Takes every start request and starts nothing. */
    protected class RecordingRunner : ProgramRunner<RunnerSettings> {
        val environments = CopyOnWriteArrayList<ExecutionEnvironment>()
        override fun getRunnerId(): String = "RunNeighbourTestCase"
        override fun canRun(executorId: String, profile: RunProfile): Boolean = executorId == DefaultRunExecutor.EXECUTOR_ID
        override fun execute(environment: ExecutionEnvironment) {
            environments += environment
        }
    }

    protected companion object {
        const val MISSING_WASMTIME = "/no/such/folder/wasmtime"
        private const val SHARED_RESOLVER = "org.jetbrains.hexana.shared.WasmDependencyResolver"
    }
}
