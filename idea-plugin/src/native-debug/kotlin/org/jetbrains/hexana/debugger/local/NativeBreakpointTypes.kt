package org.jetbrains.hexana.debugger.local

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.debugger.askCanPutLineBreakpoint

// The ids of both types are saved in workspaces and must not change.

/** Breakpoints in the lines that a language plugin allows. */
internal class NativeLineBreakpointType : XLineBreakpointType<XBreakpointProperties<*>>(
    "HexanaNativeLineBreakpoint",
    HexanaBundle.message("native.debug.breakpoint.line"),
) {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean =
        NativeDebugSupport.isSupported() &&
            NativeDebugSupport.PROVIDERS.findFirstSafe { it.askCanPutLineBreakpoint(file, line, project) } != null

    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null
}

/**
 * The platform's DAP client needs the default breakpoint of this type for every stop on a signal: without it a crash of
 * the program hangs the session. Disabling the breakpoint has no effect, because LLDB stops on fatal signals by itself.
 */
internal class NativeCrashBreakpointType : XBreakpointType<XBreakpoint<XBreakpointProperties<*>>, XBreakpointProperties<*>>(
    "HexanaNativeCrash",
    HexanaBundle.message("native.debug.breakpoint.crash"),
) {
    override fun getDisplayText(breakpoint: XBreakpoint<XBreakpointProperties<*>>): String =
        HexanaBundle.message("native.debug.breakpoint.crash.any")

    /**
     * The platform asks when a project opens, in every project, and shows the result in the Breakpoints dialog. So there
     * is none where debugging is not offered or no language plugin uses it.
     */
    override fun createDefaultBreakpoint(
        creator: XBreakpointCreator<XBreakpointProperties<*>>,
    ): XBreakpoint<XBreakpointProperties<*>>? =
        if (NativeDebugSupport.isSupported() && NativeDebugSupport.hasProvider()) {
            creator.createBreakpoint(null).apply { isEnabled = true }
        } else {
            null
        }
}
