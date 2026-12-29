package org.jetbrains.hexana.debugger

import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ProgramRunner
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import org.junit.Test
import java.util.zip.ZipFile

/**
 * Only for the task `testNativeDebugWithoutDap`. In its sandbox the native debugging module needs a platform module that
 * doesn't exist, as in Android Studio.
 */
class NativeDebugWithoutDapTest : NativeDebugTestCase() {
    private val hexana = PluginId.getId("org.jetbrains.hexana")

    @Test
    fun hexanaLoadsWithoutTheModule() {
        val plugin = PluginManagerCore.getPlugin(hexana) ?: error("Hexana is not installed")
        val jar = plugin.pluginPath.resolve("lib/modules/org.jetbrains.hexana.nativeDebug.jar").toFile()
        val descriptor = ZipFile(jar).use { zip ->
            val entry = zip.getEntry("org.jetbrains.hexana.nativeDebug.xml") ?: error("no descriptor in $jar")
            zip.getInputStream(entry).use { String(it.readBytes()) }
        }
        assertTrue("the module can be loaded, so this test proves nothing", "intellij.platform.absent" in descriptor)

        assertTrue(PluginManagerCore.isLoaded(hexana))
        registerProvider()
        assertFalse(ProgramRunner.PROGRAM_RUNNER_EP.extensionList.any { it.runnerId == NATIVE_RUNNER_ID })
        assertNull(runnerId(DefaultDebugExecutor.EXECUTOR_ID, FakeProfile()))
        assertNull(breakpointType(LINE_TYPE_ID))
        assertNull(breakpointType(CRASH_TYPE_ID))
    }
}
