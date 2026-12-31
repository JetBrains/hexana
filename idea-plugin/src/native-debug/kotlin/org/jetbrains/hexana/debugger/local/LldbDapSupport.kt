package org.jetbrains.hexana.debugger.local

import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.platform.dap.DapBreakpointsDescription
import com.intellij.platform.dap.DebugAdapterDescriptor
import com.intellij.platform.dap.DebugAdapterId
import com.intellij.platform.dap.DebugAdapterSupportProvider
import com.intellij.platform.dap.connection.CommandLineDebugAdapterHandle
import com.intellij.platform.dap.connection.DebugAdapterHandle
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import java.io.InputStream
import java.nio.file.Path

// Use no other types of the DAP module than the ones here and in NativeDebugRunner: the rest differs between 2026.2 and
// 2026.3. NativeDebugDescriptorTest checks it.

internal object LldbDapId : DebugAdapterId("hexana-lldb-dap", "LLDB")

/** The lldb-dap that [NativeDebugRunner] found for this start. */
internal val ADAPTER_PATH: Key<Path> = Key.create("hexana.lldb.dap.path")

/** The only line breakpoint type of this start. The platform's DAP client accepts one for each session. */
internal val LINE_TYPE: Key<Class<out XLineBreakpointType<*>>> = Key.create("hexana.native.debug.line.type")

internal class LldbDapSupport : DebugAdapterSupportProvider<LldbDapId> {
    override val adapterId: LldbDapId get() = LldbDapId
    override fun createDebugAdapterDescriptor(project: Project): DebugAdapterDescriptor<LldbDapId> = LldbDapDescriptor()
}

private class LldbDapDescriptor : DebugAdapterDescriptor<LldbDapId>() {
    override val id: LldbDapId get() = LldbDapId
    override lateinit var breakpointsDescription: DapBreakpointsDescription
        private set

    /** The platform creates a descriptor for each session, and calls this before it reads [breakpointsDescription]. */
    override fun configureProfileState(environment: ExecutionEnvironment, state: RunProfileState) {
        super.configureProfileState(environment, state)
        val lineType = environment.getUserData(LINE_TYPE) ?: error("NativeDebugRunner did not set the breakpoint type")
        breakpointsDescription = breakpointsDescription(lineType)
    }

    override suspend fun launchDebugAdapter(
        environment: ExecutionEnvironment,
        executionResult: ExecutionResult?,
        sessionId: String,
    ): DebugAdapterHandle {
        val adapter = environment.getUserData(ADAPTER_PATH) ?: error("NativeDebugRunner did not set the path of lldb-dap")
        val real = CommandLineDebugAdapterHandle(
            GeneralCommandLine(adapter.toString())
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE),
        )
        return object : DebugAdapterHandle by real {
            override val input: InputStream = CrashStopFilter(real.input)
        }
    }

    /**
     * The constructor has two parameters in 2026.2 and three in 2026.3: line type, crash type and, new, function type.
     * One class file can't call both, so it is chosen here. The crash type may not be `null`.
     */
    private fun breakpointsDescription(lineType: Class<out XLineBreakpointType<*>>): DapBreakpointsDescription {
        val constructor = DapBreakpointsDescription::class.java.constructors.filter { !it.isSynthetic }.maxBy { it.parameterCount }
        val arguments = arrayOfNulls<Any>(constructor.parameterCount)
        arguments[0] = lineType
        arguments[1] = NoCrashBreakpointType::class.java
        return constructor.newInstance(*arguments) as DapBreakpointsDescription
    }
}
