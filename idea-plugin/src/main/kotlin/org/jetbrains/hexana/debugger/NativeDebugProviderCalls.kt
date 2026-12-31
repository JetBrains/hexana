package org.jetbrains.hexana.debugger

import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import org.jetbrains.hexana.debugger.api.NativeDebugProvider
import org.jetbrains.hexana.debugger.api.NativeDebugTarget

// Hexana's calls of the override-only methods of NativeDebugProvider. They are here, in the jar of the interface, and not in the
// nativeDebug module: the Plugin Verifier reports a call from a content module as a use of the API by a client.

internal fun NativeDebugProvider.askIsApplicable(profile: RunProfile): Boolean = isApplicable(profile)

internal fun NativeDebugProvider.askCanPutLineBreakpoint(file: VirtualFile, line: Int, project: Project): Boolean =
    canPutLineBreakpoint(file, line, project)

internal fun NativeDebugProvider.askLineBreakpointType(): Class<out XLineBreakpointType<*>>? = lineBreakpointType()

internal fun NativeDebugProvider.askPrepareTarget(environment: ExecutionEnvironment): NativeDebugTarget = prepareTarget(environment)
