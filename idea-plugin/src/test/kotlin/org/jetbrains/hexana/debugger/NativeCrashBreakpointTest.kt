package org.jetbrains.hexana.debugger

import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebuggerManager
import org.junit.Test

/** A default breakpoint is an entry in the Breakpoints dialog. It must be there only where native debugging is offered. */
class NativeCrashBreakpointTest : NativeDebugTestCase() {
    private fun ofType(project: Project, id: String) =
        XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints.filter { it.type.id == id }

    @Test
    fun noneWithoutProvider() {
        assertNotNull(breakpointType(LINE_TYPE_ID))
        val crash = breakpointType(CRASH_TYPE_ID) ?: error("no breakpoint type $CRASH_TYPE_ID")
        val project = openProject()
        assertEquals(0, XDebuggerManager.getInstance(project).breakpointManager.getDefaultBreakpoints(crash).size)
        assertEquals(emptyList<Any>(), ofType(project, CRASH_TYPE_ID) + ofType(project, LINE_TYPE_ID))
    }

    @Test
    fun oneWithProvider() {
        assumeSupportedSystem()
        registerProvider()
        val project = openProject()
        val crash = breakpointType(CRASH_TYPE_ID) ?: error("no breakpoint type $CRASH_TYPE_ID")
        val breakpoint = XDebuggerManager.getInstance(project).breakpointManager.getDefaultBreakpoints(crash).single()
        assertTrue(breakpoint.isEnabled)
        assertEquals(listOf(breakpoint), ofType(project, CRASH_TYPE_ID))
        assertEquals(emptyList<Any>(), ofType(project, LINE_TYPE_ID))
        assertEquals("Native Crashes", crash.title)
        assertEquals("Native Line Breakpoints", lineType().title)
    }
}
