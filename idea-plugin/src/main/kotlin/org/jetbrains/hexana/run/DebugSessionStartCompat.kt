package org.jetbrains.hexana.run

import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.util.Computable
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebuggerManager

/**
 * Starts an XDebug session and returns the descriptor a
 * [com.intellij.execution.runners.GenericProgramRunner.doExecute] must return.
 *
 * On 2026.1+ (baseline 261) the `XDebugSessionBuilder` API is used:
 * `XDebugSession.getRunContentDescriptor` logs a "[Split debugger]" error
 * there, and `XSessionStartedResult.runContentDescriptor` is the designated
 * replacement. Older baselines (the plugin's floor is 252) predate the
 * builder API, so the legacy path is kept for them — the split-debugger
 * error does not exist on those versions. The paths live in separate
 * functions so the legacy IDE never touches the builder classes.
 */
internal fun startDebugSessionForRunner(
    environment: ExecutionEnvironment,
    starter: XDebugProcessStarter,
): RunContentDescriptor? =
    if (ApplicationInfo.getInstance().build.baselineVersion >= 261) {
        startWithSessionBuilder(environment, starter)
    } else {
        startWithLegacyApi(environment, starter)
    }

private fun startWithSessionBuilder(
    environment: ExecutionEnvironment,
    starter: XDebugProcessStarter,
): RunContentDescriptor? =
    XDebuggerManager.getInstance(environment.project)
        .newSessionBuilder(starter)
        .environment(environment)
        .startSession()
        .runContentDescriptor

@Suppress("DEPRECATION")
private fun startWithLegacyApi(
    environment: ExecutionEnvironment,
    starter: XDebugProcessStarter,
): RunContentDescriptor? =
    XDebuggerManager.getInstance(environment.project)
        .startSession(environment, starter)
        .runContentDescriptor

/**
 * Runs [action] on the EDT with the write-intent lock, which run
 * configurations get from the platform but Attach to Process does not: its
 * dialog calls the debugger from a plain Swing event. Before 2026.2 the
 * platform refuses modal progress there ("Running sync tasks on pure EDT
 * (w/o IW lock) is dangerous").
 *
 * Keep the explicit [Computable]: the `ThrowableComputable` overload was
 * renamed in 2026.2, so a call to it does not link on every supported IDE.
 */
internal fun <T> withWriteIntentOnEdt(action: () -> T): T =
    WriteIntentReadAction.compute(Computable { action() })

/**
 * Starts and shows an XDebug session that has no run configuration behind
 * it, such as one created by Run | Attach to Process. Uses the same
 * builder/legacy split as [startDebugSessionForRunner]. Must run on the EDT.
 */
internal fun startAttachedDebugSession(
    project: com.intellij.openapi.project.Project,
    sessionName: String,
    starter: XDebugProcessStarter,
) = withWriteIntentOnEdt {
    if (ApplicationInfo.getInstance().build.baselineVersion >= 261) {
        startAttachedWithSessionBuilder(project, sessionName, starter)
    } else {
        startAttachedWithLegacyApi(project, sessionName, starter)
    }
}

private fun startAttachedWithSessionBuilder(
    project: com.intellij.openapi.project.Project,
    sessionName: String,
    starter: XDebugProcessStarter,
) {
    // Without an ExecutionEnvironment the builder must be told to show the
    // tab: its default (showTab = false) is only valid with an environment and
    // fails with "Environment must be provided when showTab is false".
    val builder = XDebuggerManager.getInstance(project)
        .newSessionBuilder(starter)
        .sessionName(sessionName)
    try {
        builder.showTab(true)
    } catch (_: NoSuchMethodError) {
        // A builder without showTab(): the legacy call shows the tab itself.
        startAttachedWithLegacyApi(project, sessionName, starter)
        return
    }
    builder.startSession()
}

@Suppress("DEPRECATION")
private fun startAttachedWithLegacyApi(
    project: com.intellij.openapi.project.Project,
    sessionName: String,
    starter: XDebugProcessStarter,
) {
    XDebuggerManager.getInstance(project).startSessionAndShowTab(sessionName, null, starter)
}
