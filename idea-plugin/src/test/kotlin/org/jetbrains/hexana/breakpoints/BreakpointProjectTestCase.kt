package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointType
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.readText

/** A project folder on disk that can be opened several times, with both files that hold the breakpoints. */
abstract class BreakpointProjectTestCase : BasePlatformTestCase() {
    protected lateinit var settings: Path
    protected val workspace: Path get() = settings.resolve("workspace.xml")
    protected val registryFile: Path get() = settings.resolve("hexanaBinaryBreakpoints.xml")

    override fun setUp() {
        super.setUp()
        settings = FileUtil.createTempDirectory("breakpoints", null).toPath().resolve(".idea").createDirectory()
    }

    /** One run of the IDE. The settings are saved at its end. */
    protected fun inProject(check: (Project) -> Unit) {
        val project = PlatformTestUtil.loadAndOpenProject(settings.parent, testRootDisposable)
        try {
            project.service<XBreakpointMirror>()
            PlatformTestUtil.waitWithEventsDispatching(
                { "both stores have the same breakpoints: registry ${registryIds(project)}, IDE ${xbpIds(project)}" },
                { xbpIds(project) == registryIds(project) },
                10,
            )
            check(project)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("both stores have the same breakpoints at the end", registryIds(project), xbpIds(project))
            PlatformTestUtil.saveProject(project, true)
            val saved = workspace.readText()
            for (id in registryIds(project)) assertTrue("the breakpoint $id is saved", id in saved)
        } finally {
            PlatformTestUtil.forceCloseProjectWithoutSaving(project)
        }
    }

    /** Sorted lists, not sets: two XBreakpoints can have the same id. */
    private fun registryIds(project: Project): List<String> =
        BinaryBreakpointRegistry.getInstance(project).breakpoints.value.map { it.id }.sorted()

    private fun xbpIds(project: Project): List<String> = findXbps(project).map { it.properties?.registryId.orEmpty() }.sorted()

    /** The enabled states by id. Fails if two XBreakpoints have the same id. */
    protected fun xbps(project: Project): Map<String, Boolean> {
        val ids = xbpIds(project)
        assertEquals("every XBreakpoint has its own id", ids.distinct(), ids)
        return findXbps(project).associate { it.properties.registryId to it.isEnabled }
    }

    protected fun findXbps(project: Project): Collection<XBreakpoint<HexanaBinaryBreakpointProperties>> =
        XDebuggerManager.getInstance(project).breakpointManager
            .getBreakpoints(XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(HexanaBinaryBreakpointType::class.java))
}
