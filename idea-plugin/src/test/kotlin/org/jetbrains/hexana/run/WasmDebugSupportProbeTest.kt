package org.jetbrains.hexana.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertThrows as assertFailsAndReturn

/** The runtimes are replaced by shell scripts that answer like the real ones, so Windows is skipped. */
class WasmDebugSupportProbeTest : BasePlatformTestCase() {

    fun testIwasmWithoutDebugServerIsRejected() {
        if (SystemInfo.isWindows) return
        val iwasm = fakeRuntime("iwasm", IWASM_HELP, exitCode = 1)

        val error = assertFailsAndReturn(ExecutionException::class.java) { WasmDebugRunner.probeWamrDebugSupport(iwasm) }

        assertEquals(iwasmRejection(iwasm), error.message)
    }

    fun testIwasmWithDebugServerIsAccepted() {
        if (SystemInfo.isWindows) return
        val help = "$IWASM_HELP\n  -g=ip:port               Set the debug sever address, default is debug disabled"

        WasmDebugRunner.probeWamrDebugSupport(fakeRuntime("iwasm", help, exitCode = 1))
    }

    fun testRelativePathIsProbedInTheWorkingDirectory() {
        if (SystemInfo.isWindows) return
        val directory = File(fakeRuntime("iwasm", IWASM_HELP, exitCode = 1)).parent

        val error = assertFailsAndReturn(ExecutionException::class.java) {
            WasmDebugRunner.probeWamrDebugSupport("./iwasm", directory)
        }

        assertEquals(iwasmRejection("./iwasm"), error.message)
    }

    fun testBareCommandNameIsShownResolved() {
        if (SystemInfo.isWindows) return

        assertEquals(PathEnvironmentVariableUtil.findInPath("sh")!!.absolutePath, WasmDebugRunner.displayedPath("sh"))
        assertEquals("hexana-no-such-runtime", WasmDebugRunner.displayedPath("hexana-no-such-runtime"))
    }

    fun testWasmtimeWithoutDebugServerIsRejected() {
        if (SystemInfo.isWindows) return
        val wasmtime = fakeRuntime("wasmtime", WASMTIME_HELP, exitCode = 0, version = "wasmtime 52.0.1")

        val error = assertFailsAndReturn(ExecutionException::class.java) { WasmDebugRunner.probeWasmtimeGdbSupport(wasmtime) }

        assertEquals(wasmtimeRejection(wasmtime, "wasmtime 52.0.1"), error.message)
    }

    /** wasmtime puts the name it was started under into the usage line. */
    fun testRenamedWasmtimeWithoutDebugServerIsRejected() {
        if (SystemInfo.isWindows) return
        for (name in listOf("wasmtime-52", "wt", "my wasmtime")) {
            val help = WASMTIME_HELP.replace("Usage: wasmtime run", "Usage: $name run")
            val wasmtime = fakeRuntime(name, help, exitCode = 0, version = "wasmtime 52.0.1")

            val error = assertFailsAndReturn(name, ExecutionException::class.java) {
                WasmDebugRunner.probeWasmtimeGdbSupport(wasmtime)
            }

            assertEquals(wasmtimeRejection(wasmtime, "wasmtime 52.0.1"), error.message)
        }
    }

    fun testWasmtimeWithDebugServerIsAccepted() {
        if (SystemInfo.isWindows) return
        val help = "$WASMTIME_HELP\n  -g, --gdbstub <[ADDR:]PORT>"

        WasmDebugRunner.probeWasmtimeGdbSupport(fakeRuntime("wasmtime", help, exitCode = 0))
    }

    fun testWasmtimeThatFailsIsNotTakenForOneWithoutDebugServer() {
        if (SystemInfo.isWindows) return
        val loaderError = "wasmtime: /lib64/libc.so.6: version GLIBC_2.38 not found (required by wasmtime)"

        WasmDebugRunner.probeWasmtimeGdbSupport(fakeRuntime("wasmtime", loaderError, exitCode = 1))
    }

    fun testWasmtimeWithoutOutputIsNotTakenForOneWithoutDebugServer() {
        if (SystemInfo.isWindows) return

        WasmDebugRunner.probeWasmtimeGdbSupport(fakeRuntime("wasmtime", "", exitCode = 0))
    }

    fun testProbeThatCannotRunLetsTheStartGoOn() {
        val missing = "/nonexistent/hexana-runtime"

        WasmDebugRunner.probeWamrDebugSupport(missing)
        WasmDebugRunner.probeWasmtimeGdbSupport(missing)
    }

    fun testIwasmWithoutDebugServerIsNeverLaunched() {
        if (SystemInfo.isWindows) return
        val iwasm = fakeRuntime("iwasm", IWASM_HELP, exitCode = 1)
        val configuration = configuration(WasmEngine.WAMR).apply { wamrPath = iwasm }

        assertFailsAndReturn(ExecutionException::class.java) { WasmDebugRunner().prepareWamrSession(configuration) }

        assertEquals(listOf("--help"), callsOf(iwasm))
    }

    fun testWasmtimeWithoutDebugServerIsNeverLaunched() {
        if (SystemInfo.isWindows) return
        val wasmtime = fakeRuntime("wasmtime", WASMTIME_HELP, exitCode = 0)
        val configuration = configuration(WasmEngine.WASMTIME).apply { wasmtimePath = wasmtime }
        val runner = WasmDebugRunner()
        val settings = RunManager.getInstance(project).createConfiguration(configuration, configuration.factory!!)
        val environment = ExecutionEnvironment(DefaultDebugExecutor.getDebugExecutorInstance(), runner, settings, project)

        assertFailsAndReturn(ExecutionException::class.java) { runner.prepareWasmtimeGdbSession(configuration, environment) }

        assertEquals(listOf("run --help", "--version"), callsOf(wasmtime))
    }

    private fun iwasmRejection(path: String): String =
        "This iwasm build has no debug server (-g): $path. Use an iwasm built with WAMR_BUILD_DEBUG_INTERP=1."

    private fun wasmtimeRejection(path: String, version: String): String =
        "This wasmtime build has no debug server (-g): $path ($version). " +
            "Use an official release binary from https://github.com/bytecodealliance/wasmtime/releases. " +
            "Versions below 44 are too old."

    /** A configuration that debugs an empty core module. */
    private fun configuration(selected: WasmEngine): WasmRunConfiguration {
        val module = File(temporaryDirectory(), "empty.wasm")
        module.writeBytes(byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0))
        val factory = ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
            .configurationFactories.first { it is WasmConfigurationFactory }
        val settings = RunManager.getInstance(project).createConfiguration(module.name, factory)
        return (settings.configuration as WasmRunConfiguration).apply {
            engine = selected
            wasmFilePath = module.path
        }
    }

    private fun temporaryDirectory(): File {
        val directory = Files.createTempDirectory("hexana-probe").toFile()
        Disposer.register(testRootDisposable) { directory.deleteRecursively() }
        return directory
    }

    /**
     * A script that records its arguments, prints [output] and exits with [exitCode].
     * With a [version], it answers `--version` with that instead.
     */
    private fun fakeRuntime(name: String, output: String, exitCode: Int, version: String? = null): String {
        val script = File(temporaryDirectory(), name)
        val print = if (output.isEmpty()) "" else "cat <<'EOF'\n$output\nEOF\n"
        val answerVersion = version?.let { "[ \"$1\" = --version ] && echo '$it' && exit 0\n" }.orEmpty()
        script.writeText("#!/bin/sh\necho \"$*\" >> \"${script.absolutePath}.calls\"\n$answerVersion${print}exit $exitCode\n")
        check(script.setExecutable(true))
        return script.absolutePath
    }

    private fun callsOf(runtime: String): List<String> = File("$runtime.calls").readLines()

    private companion object {
        const val IWASM_HELP =
            "Usage: iwasm [-options] wasm_file [args...]\noptions:\n  --version                Show version information"

        /** The beginning of `wasmtime run --help` of the Homebrew 52.0.1. */
        const val WASMTIME_HELP =
            "Runs a WebAssembly module\n\nUsage: wasmtime run [OPTIONS] <WASM>...\n\nArguments:\n  <WASM>..."
    }
}
