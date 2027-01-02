package org.jetbrains.hexana.breakpoints.context

import com.intellij.openapi.project.Project
import com.intellij.tasks.context.WorkingContextProvider
import org.jdom.Element
import org.jetbrains.hexana.breakpoints.XBreakpointMirror

/**
 * Keeps the binary breakpoints when the platform clears or loads a saved context, for example on a branch or task switch.
 *
 * It saves nothing, because the registry has the breakpoints of all branches. The platform still writes an empty element with
 * this id into each context, and calls [loadContext] only if the element is there. Some callers load without clearing first,
 * so both methods are needed.
 */
internal class BinaryBreakpointContextProvider : WorkingContextProvider() {
    override fun getId(): String = "hexanaBinaryBreakpoints"
    override fun getDescription(): String = "Hexana binary breakpoints"
    override fun saveContext(project: Project, toElement: Element) = Unit
    override fun loadContext(project: Project, fromElement: Element) =
        XBreakpointMirror.getInstance(project).beforeContextChange()
    override fun clearContext(project: Project) = XBreakpointMirror.getInstance(project).beforeContextChange()
}
