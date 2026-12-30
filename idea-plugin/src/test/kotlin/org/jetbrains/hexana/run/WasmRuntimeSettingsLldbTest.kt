package org.jetbrains.hexana.run

import org.jetbrains.hexana.firmware.debug.FirmwareDebugRunner

class WasmRuntimeSettingsLldbTest : WasmLldbTestCase() {

    fun testTheChosenWasiSdkIsUsed() {
        val lldb = installWasiSdk(33)
        storage.setActiveVersion(33)

        assertUsed(ResolvedLldb(lldb, LldbSource.WASI_SDK, 33))
    }

    fun testWithoutAChoiceTheDefaultIsUsed() {
        installWasiSdk(33)
        storage.setActiveVersion(33)
        storage.setActiveVersion(null)

        assertUsed(ResolvedLldb(defaultLldb, LldbSource.DEFAULT))
    }

    fun testAChosenWasiSdkWithoutFilesGivesTheDefault() {
        installWasiSdk(33)
        storage.setActiveVersion(33)
        check(storage.installDir(33).toFile().deleteRecursively())

        assertUsed(ResolvedLldb(defaultLldb, LldbSource.DEFAULT))
    }

    fun testASetPathWinsOverTheChosenWasiSdk() {
        val lldb = installWasiSdk(33)
        storage.setActiveVersion(33)
        settings.lldbPathInUi = "/settings/lldb"

        assertUsed(ResolvedLldb("/settings/lldb", LldbSource.SETTINGS))
        assertEquals(ResolvedLldb(lldb, LldbSource.WASI_SDK, 33), settings.resolveLldbWithoutSettingsPath())
        assertEquals(
            ResolvedLldb("/run/lldb", LldbSource.RUN_CONFIGURATION),
            WasmDebugRunner.resolveLldb(configuration(WasmEngine.WAMR, "iwasm", lldb = "/run/lldb")),
        )
    }

    fun testABareCommandIsTheFileItStandsForOnPath() {
        settings.lldbPathInUi = " $COMMAND "
        assertUsed(ResolvedLldb(commandFile, LldbSource.SETTINGS))

        settings.lldbPathInUi = UNKNOWN_COMMAND
        assertUsed(ResolvedLldb(UNKNOWN_COMMAND, LldbSource.SETTINGS))
        assertEquals(
            ResolvedLldb(commandFile, LldbSource.RUN_CONFIGURATION),
            WasmDebugRunner.resolveLldb(configuration(WasmEngine.WAMR, "iwasm", lldb = COMMAND)),
        )
    }

    /** The LLDB of a wasi-sdk is built for WebAssembly only. */
    fun testFirmwareDebuggingIgnoresTheChosenWasiSdk() {
        installWasiSdk(33)
        storage.setActiveVersion(33)

        assertEquals(WasmDebugRunner.resolveDefaultLldbPath(), FirmwareDebugRunner.effectiveLldbExe())

        settings.lldbPathInUi = "/settings/lldb"
        assertEquals("/settings/lldb", FirmwareDebugRunner.effectiveLldbExe())
    }

    private fun assertUsed(expected: ResolvedLldb) {
        assertEquals(expected.path, settings.effectiveLldbPath())
        assertEquals(expected, settings.resolveLldb())
        assertEquals(expected, WasmDebugRunner.resolveLldb(configuration(WasmEngine.WASMTIME, "wasmtime")))
    }
}
