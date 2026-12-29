package org.jetbrains.hexana.debugger.local

import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.platform.dap.DapBreakpointsDescription
import com.intellij.platform.dap.DebugAdapterDescriptor
import com.intellij.platform.dap.DebugAdapterId
import com.intellij.platform.dap.DebugAdapterSupportProvider
import com.intellij.platform.dap.connection.CommandLineDebugAdapterHandle
import com.intellij.platform.dap.connection.DebugAdapterHandle
import java.nio.file.Path

// Use no other types of the DAP module than the ones here and in NativeDebugRunner: the rest differs between 2026.2 and
// 2026.3. NativeDebugDescriptorTest checks it.

internal object LldbDapId : DebugAdapterId("hexana-lldb-dap", "LLDB")

/** The lldb-dap that [NativeDebugRunner] found for this start. */
internal val ADAPTER_PATH: Key<Path> = Key.create("hexana.lldb.dap.path")

internal class LldbDapSupport : DebugAdapterSupportProvider<LldbDapId> {
    override val adapterId: LldbDapId get() = LldbDapId
    override fun createDebugAdapterDescriptor(project: Project): DebugAdapterDescriptor<LldbDapId> = LldbDapDescriptor()
}

private class LldbDapDescriptor : DebugAdapterDescriptor<LldbDapId>() {
    override val id: LldbDapId get() = LldbDapId
    override val breakpointsDescription: DapBreakpointsDescription = breakpointsDescription()

    override suspend fun launchDebugAdapter(
        environment: ExecutionEnvironment,
        executionResult: ExecutionResult?,
        sessionId: String,
    ): DebugAdapterHandle {
        val adapter = environment.getUserData(ADAPTER_PATH) ?: error("NativeDebugRunner did not set the path of lldb-dap")
        return CommandLineDebugAdapterHandle(
            GeneralCommandLine(adapter.toString())
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE),
        )
    }

    /**
     * The constructor has two parameters in 2026.2 and three in 2026.3: line type, crash type and, new, function type.
     * One class file can't call both, so it is chosen here. The crash type may not be `null`.
     */
    private fun breakpointsDescription(): DapBreakpointsDescription {
        val constructor = DapBreakpointsDescription::class.java.constructors.filter { !it.isSynthetic }.maxBy { it.parameterCount }
        val arguments = arrayOfNulls<Any>(constructor.parameterCount)
        arguments[0] = NativeLineBreakpointType::class.java
        arguments[1] = NativeCrashBreakpointType::class.java
        return constructor.newInstance(*arguments) as DapBreakpointsDescription
    }
}
