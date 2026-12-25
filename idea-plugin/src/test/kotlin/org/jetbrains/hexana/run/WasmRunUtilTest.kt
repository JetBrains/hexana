package org.jetbrains.hexana.run

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.ui.PartialComponentSamples
import java.io.File

/** What happens after the user confirms Run for `wasi:cli/run`: dependencies are resolved, then the run starts. */
class WasmRunUtilTest : BasePlatformTestCase() {

    fun testReadableComponentStarts() = assertStarts("C", PartialComponentSamples.RUN_READABLE)

    fun testComponentWithBrokenExportStarts() = assertStarts("X", PartialComponentSamples.RUN_WITH_BROKEN_EXPORT)

    /** Its import makes the resolver scan the folder, where the component itself lies. */
    fun testComponentWithImportAndBrokenExportStarts() =
        assertStarts("Y", PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT)

    private fun assertStarts(name: String, content: ByteArray) {
        val runner = RecordingRunner()
        ExtensionTestUtil.maskExtensions(ProgramRunner.PROGRAM_RUNNER_EP, listOf<ProgramRunner<*>>(runner), testRootDisposable)

        // The resolver scans real files; package.json makes the folder the root of the scan.
        val folder = FileUtil.createTempDirectory("wasm-run-", null)
        File(folder, "package.json").writeText("{}")
        val wasm = File(folder, "$name.wasm").apply { writeBytes(content) }
        val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(wasm)) { "no virtual file for $wasm" }

        val runManager = RunManager.getInstance(project)
        runManager.selectedConfiguration = null
        val settings = runWasmConfiguration(project, file, "", "", "", WasmEngine.WASMTIME)
        try {
            PlatformTestUtil.waitWithEventsDispatching("start of $name was not requested", { runner.started.isNotEmpty() }, 10)
            assertSame(settings, runManager.selectedConfiguration)
            assertEquals(file.path, (runner.started.single() as WasmRunConfiguration).wasmFilePath)
        } finally {
            runManager.removeConfiguration(settings)
            FileUtil.delete(folder)
        }
    }

    /** Takes every start request and starts nothing. */
    private class RecordingRunner : ProgramRunner<RunnerSettings> {
        val started = mutableListOf<RunProfile>()
        override fun getRunnerId(): String = "WasmRunUtilTest"
        override fun canRun(executorId: String, profile: RunProfile): Boolean = executorId == DefaultRunExecutor.EXECUTOR_ID
        override fun execute(environment: ExecutionEnvironment) {
            started += environment.runProfile
        }
    }
}
