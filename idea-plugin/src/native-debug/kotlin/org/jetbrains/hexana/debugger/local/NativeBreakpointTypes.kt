package org.jetbrains.hexana.debugger.local

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.debugger.askCanPutLineBreakpoint
import org.jetbrains.hexana.debugger.askLineBreakpointType

/**
 * Breakpoints in the lines of language plugins that have no breakpoint type of their own.
 *
 * The id is saved in workspaces and must not change.
 */
internal class NativeLineBreakpointType : XLineBreakpointType<XBreakpointProperties<*>>(
    "HexanaNativeLineBreakpoint",
    HexanaBundle.message("native.debug.breakpoint.line"),
) {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean {
        if (!NativeDebugSupport.isSupported()) return false
        var needed = false
        var ownType = false
        NativeDebugSupport.PROVIDERS.forEachExtensionSafe {
            if (it.askCanPutLineBreakpoint(file, line, project)) {
                if (it.askLineBreakpointType() == null) needed = true else ownType = true
            }
        }
        // One dot in each line: the type of a language plugin wins.
        return needed && !ownType
    }

    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null
}

/**
 * Only a class to name: the platform's DAP client requires an exception breakpoint type. It is registered nowhere, so
 * there is no such breakpoint. No session needs one, because [CrashStopFilter] changes the stops that would.
 */
internal abstract class NoCrashBreakpointType :
    XBreakpointType<XBreakpoint<XBreakpointProperties<*>>, XBreakpointProperties<*>>("HexanaNoCrashBreakpoint", "")
