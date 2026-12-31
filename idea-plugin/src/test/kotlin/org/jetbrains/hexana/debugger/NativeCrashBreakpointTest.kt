package org.jetbrains.hexana.debugger

import com.intellij.xdebugger.XDebuggerManager
import org.junit.Test

/** A crash always stops the session, so the Breakpoints dialog has no entry for it. */
class NativeCrashBreakpointTest : NativeDebugTestCase() {
    private fun assertNoBreakpointsInNewProject() {
        assertNull(breakpointType(CRASH_TYPE_ID))
        val ids = XDebuggerManager.getInstance(openProject()).breakpointManager.allBreakpoints.map { it.type.id }
        assertEquals(emptyList<String>(), ids.filter { it == CRASH_TYPE_ID || it == LINE_TYPE_ID })
    }

    @Test
    fun noneWithoutProvider() {
        assertEquals("Native Line Breakpoints", lineType().title)
        assertNoBreakpointsInNewProject()
    }

    @Test
    fun noneWithProvider() {
        assumeSupportedSystem()
        registerProvider()
        assertNoBreakpointsInNewProject()
    }
}
