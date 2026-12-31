package org.jetbrains.hexana.debugger.api

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import org.jetbrains.annotations.ApiStatus
import java.util.Collections

/**
 * Lets a language plugin debug the native programs of its run configurations with Hexana.
 *
 * The plugin says which run configurations and which source files it is responsible for, and builds the
 * program with debug information. Hexana finds the debugger, starts the program under it, and owns the session.
 *
 * Works in IDEs of version 2026.2 or later that have the platform's DAP client, on macOS and Linux. Elsewhere the
 * extension can be registered, but Hexana offers no Debug and no breakpoints for it.
 *
 * The extension point is `org.jetbrains.hexana.nativeDebugProvider`. In the `plugin.xml` of the language plugin:
 * ```xml
 * <depends>org.jetbrains.hexana</depends>
 *
 * <extensions defaultExtensionNs="org.jetbrains.hexana">
 *     <nativeDebugProvider implementation="com.example.lang.LangDebugProvider"/>
 * </extensions>
 * ```
 * A minimal provider, where `LangRunConfiguration` and its `build` stand for the code of the language plugin:
 * ```kotlin
 * class LangDebugProvider : NativeDebugProvider {
 *     override fun isApplicable(profile: RunProfile): Boolean = profile is LangRunConfiguration
 *
 *     override fun canPutLineBreakpoint(file: VirtualFile, line: Int, project: Project): Boolean = file.extension == "lang"
 *
 *     override fun prepareTarget(environment: ExecutionEnvironment): NativeDebugTarget {
 *         // Compiles with debug information, returns the path of the program, throws ExecutionException on errors.
 *         val program = (environment.runProfile as LangRunConfiguration).build()
 *         return NativeDebugTarget.LocalProgram(GeneralCommandLine(program.toString()))
 *     }
 * }
 * ```
 * The `getState` of the run configuration must return a state for the Debug executor, not `null`: the platform asks for
 * it before it calls Hexana, and without one nothing starts and no error is shown. Hexana does not execute that state.
 *
 * A plugin that has a line breakpoint type of its own can keep it, see [lineBreakpointType].
 *
 * The methods are override-only: a language plugin implements them, and only Hexana calls them.
 */
@ApiStatus.Experimental
interface NativeDebugProvider {
    /**
     * Whether Hexana may offer Debug for [profile]. Called often and on any thread, also on the EDT:
     * look only at the settings of [profile], without I/O.
     *
     * Do not register a runner of your own for the Debug executor and the same profile.
     */
    @ApiStatus.OverrideOnly
    fun isApplicable(profile: RunProfile): Boolean

    /**
     * Whether the user may set a breakpoint at [line], counted from 0, of [file]. Called often and on any thread,
     * also on the EDT. Usually a check of the file type. A language whose compiler has debug information only for
     * some lines can look at [line] too.
     */
    @ApiStatus.OverrideOnly
    fun canPutLineBreakpoint(file: VirtualFile, line: Int, project: Project): Boolean

    /**
     * The line breakpoint type that sessions of this provider use, or `null` (default) for Hexana's own type.
     *
     * Otherwise the class of a type that the plugin registers as `<xdebugger.breakpointType>`: exactly that class, not
     * a superclass. If it is not registered, Debug shows an error, and Hexana still offers no breakpoint in the lines of
     * this provider, so the user can set none there.
     *
     * Breakpoints of Hexana's type that the user already set in these lines stay visible, but are not used once the
     * provider names its own type.
     *
     * Always return the same answer. Called often and on any thread, also on the EDT.
     *
     * [canPutLineBreakpoint] is still needed. It says which lines belong to this provider, and Hexana offers no
     * breakpoint of its own there. It should give the same answer as `canPutAt` of the type.
     *
     * The session takes these settings from a breakpoint: position, enabled, condition, log expression, suspend policy
     * and temporary. The debugger (LLDB) evaluates conditions and log expressions, not the plugin. A breakpoint with a log
     * expression prints the value and does not stop, even if it is set to suspend. The properties and the handlers of the
     * type are not used.
     *
     * The Breakpoints dialog has a field for the condition only if the type has an editors provider.
     */
    @ApiStatus.OverrideOnly
    fun lineBreakpointType(): Class<out XLineBreakpointType<*>>? = null

    /**
     * Builds the program and says how to start it. Called once for each click on Debug, after all documents
     * are saved, on a background thread, without a read lock, under a progress that the user can cancel.
     *
     * Call `ProgressManager.checkCanceled()` while waiting, or run the compiler with the current progress
     * indicator. The program must not be started here.
     *
     * @throws ExecutionException if there is nothing to debug. Its message is shown to the user, so a failed
     * build should put the first errors of the compiler there.
     */
    @ApiStatus.OverrideOnly
    @RequiresBackgroundThread
    @Throws(ExecutionException::class)
    fun prepareTarget(environment: ExecutionEnvironment): NativeDebugTarget
}

/**
 * What to debug. Create one of the subclasses. Hexana may add others, so do not use this type in an
 * exhaustive `when`.
 */
@ApiStatus.Experimental
sealed class NativeDebugTarget {
    /**
     * A program on this computer that the debugger starts. Hexana does not delete it.
     *
     * The program needs DWARF line information, inside it or in a `.dSYM` next to it. The source paths there must be
     * absolute and canonical, without symlinks: on macOS `/private/tmp`, not `/tmp`. Otherwise breakpoints are not hit.
     *
     * @property commandLine the absolute path of the program itself, not of a build tool, with its arguments, working
     * directory and environment. Without a working directory the program starts in its own folder. Redirected input
     * is ignored.
     * @property stopAtFunctions names of functions that the runtime of the language calls when the program fails, such
     * as an overflow trap. The debugger stops when one of them is entered, and the failing line is in a frame below.
     * Exact names, no patterns. Names that the program does not have are ignored. The list is copied, so a later change of
     * the list that was passed in has no effect.
     * @throws IllegalArgumentException if a name has other characters than letters, digits, `_`, `$`, `.` and `:`, or
     * starts with a digit or `:`
     */
    class LocalProgram(
        val commandLine: GeneralCommandLine,
        stopAtFunctions: List<String>,
    ) : NativeDebugTarget() {
        // A copy that cannot be changed: only the names that were checked may reach the debugger.
        val stopAtFunctions: List<String> = Collections.unmodifiableList(ArrayList(stopAtFunctions))

        // Not a default value: its synthetic constructor would break compiled callers when a parameter is added.
        constructor(commandLine: GeneralCommandLine) : this(commandLine, emptyList())

        init {
            // The names become a part of an LLDB command.
            for (name in this.stopAtFunctions) require(FUNCTION_NAME.matches(name)) { "Not a function name: '$name'" }
        }
    }

    private companion object {
        val FUNCTION_NAME = Regex("[A-Za-z_$.][A-Za-z0-9_$.:]*")
    }
}
