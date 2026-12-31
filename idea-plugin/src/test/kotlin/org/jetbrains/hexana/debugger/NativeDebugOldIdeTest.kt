package org.jetbrains.hexana.debugger

import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.xdebugger.XDebuggerManager
import org.junit.Test
import java.nio.file.Files

/**
 * Only for the task `testNativeDebugOnFloor`. IDEs before 2026.2 have the DAP module too, so the native debugging module is
 * loaded there, and only the check of the version keeps it silent.
 */
class NativeDebugOldIdeTest : NativeDebugTestCase() {
    @Test
    fun nothingIsOffered() {
        assertEquals(252, ApplicationInfo.getInstance().build.baselineVersion)
        assertTrue(PluginManagerCore.isLoaded(PluginId.getId("org.jetbrains.hexana")))
        registerProvider()

        assertNull(runnerId(DefaultDebugExecutor.EXECUTOR_ID, FakeProfile()))
        // The type is there. If it is not, the module was skipped, and this test no longer checks the version check.
        assertFalse(lineType().canPutAt(virtualFile(writeSource()), 1, project))
        assertNull(breakpointType(CRASH_TYPE_ID))

        val project = openProject()
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        assertEquals(emptyList<Any>(), manager.allBreakpoints.filter { it.type.id == CRASH_TYPE_ID || it.type.id == LINE_TYPE_ID })

        val log = PathManager.getLogDir().resolve("idea.log")
        assertTrue("no log at $log", Files.exists(log))
        val errors = Files.readAllLines(log).filter { " ERROR " in it || " SEVERE " in it }
            .filter { "hexana.debugger" in it || "nativeDebug" in it }
        assertEquals(emptyList<String>(), errors)
    }
}
