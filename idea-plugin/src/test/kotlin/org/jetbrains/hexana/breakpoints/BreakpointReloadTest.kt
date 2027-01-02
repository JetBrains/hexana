package org.jetbrains.hexana.breakpoints

import com.intellij.configurationStore.BatchUpdateListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.JDOMUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointListener
import com.intellij.xdebugger.breakpoints.XBreakpointType
import org.jdom.Element
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/**
 * `workspace.xml` changes on disk while the project is open, for example by an update from version control. The platform then
 * removes all its breakpoints and adds those of the file. The tests change the file itself and let the platform notice it.
 */
class BreakpointReloadTest : BreakpointProjectTestCase() {

    fun testReload_keepsBreakpoints() {
        lateinit var expected: List<BinaryBreakpoint>
        inProject { project ->
            expected = addThreeBreakpoints(project)
            reload(project) { editWorkspace(::changeTimeStamps) }
            assertStores(project, expected)
        }
        inProject { project -> assertStores(project, expected) }
    }

    fun testReload_fileWithoutBreakpoints() = inProject { project ->
        val expected = addThreeBreakpoints(project)
        reload(project) { editWorkspace { component -> component.rows().forEach { it.detach() } } }
        assertStores(project, expected)

        PlatformTestUtil.saveProject(project, true)
        reload(project) { workspace.deleteExisting() }
        assertStores(project, expected)
    }

    /** The same rule as at project open: the registry wins, except for a disabled XBreakpoint without the marker. */
    fun testReload_enabledStateDiffers() = inProject { project ->
        val (on, off, onWithoutMarker) = addThreeBreakpoints(project)
        reload(project) {
            editWorkspace { component ->
                component.row(on.id).removeAttribute("enabled")
                component.row(off.id).setAttribute("enabled", "true")
                component.row(onWithoutMarker.id).removeAttribute("enabled")
                component.row(onWithoutMarker.id).getChild("properties").removeAttribute("enabledInSync")
            }
        }
        assertStores(project, listOf(on, off, onWithoutMarker.copy(enabled = false)))
    }

    fun testReload_removedBreakpointStaysRemoved() = inProject { project ->
        val (first, second, removed) = addThreeBreakpoints(project)
        XBreakpointMirror.getInstance(project).remove(removed.id)
        settle(project)
        reload(project) {
            editWorkspace { component ->
                component.row(removed.id)
                changeTimeStamps(component)
            }
        }
        assertStores(project, listOf(first, second))
    }

    fun testReload_bothFilesChange() = inProject { project ->
        val (dropped, moved, kept) = addThreeBreakpoints(project)
        reload(project) {
            editWorkspace(::changeTimeStamps)
            edit(registryFile, "HexanaBinaryBreakpoints") { component ->
                component.entry(moved.id).option("byteOffset").setAttribute("value", "64")
                val added = component.entry(kept.id).clone()
                added.option("id").setAttribute("value", ADDED)
                added.option("byteOffset").setAttribute("value", "65")
                component.option("entries").addContent(added)
                component.entry(dropped.id).detach()
            }
        }
        assertStores(project, listOf(moved.at(64), kept, kept.copy(id = ADDED).at(65)))
    }

    /** Both removals come before any event that the end of the reload has queued. */
    fun testRemovalAfterReload() = inProject { project ->
        val (inDialog, inMenu, kept) = addThreeBreakpoints(project)
        reload(
            project,
            atTheEnd = {
                val xbp = findXbps(project).single { it.properties.registryId == inDialog.id }
                XDebuggerManager.getInstance(project).breakpointManager.removeBreakpoint(xbp)
                XBreakpointMirror.getInstance(project).remove(inMenu.id)
            },
        ) { editWorkspace(::changeTimeStamps) }
        assertStores(project, listOf(kept))
    }

    /** The end of a batch queues the adoption, and that queues the removal of the orphan. The project closes between the two. */
    fun testClosedProject_queuedOrphanRemovalDoesNotRun() = assertOrphanSurvivesClosing("")

    /** The sync after the adoption queues a second removal for an orphan that has an id. */
    fun testClosedProject_queuedRemovalByTheSyncDoesNotRun() = assertOrphanSurvivesClosing(ADDED)

    /** The batch drops the XBreakpoint of an entry, and the sync after the adoption queues its creation. */
    fun testClosedProject_queuedCreationDoesNotRun() {
        val project = openProject()
        assertTrue(BinaryBreakpointRegistry.getInstance(project).toggle(IDENTITY, anchor(1), null))
        PlatformTestUtil.waitWithEventsDispatching("the XBreakpoint is created", { findXbps(project).isNotEmpty() }, 10)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val xbp = findXbps(project).single()

        closeAfterBatch(project) { runWriteAction { manager.removeBreakpoint(xbp) } }

        assertEquals("the XBreakpoints of the closed project", 0, manager.getBreakpoints(xbpType()).size)
    }

    // ---- Closing ----

    private fun assertOrphanSurvivesClosing(registryId: String) {
        val project = openProject()
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val properties = HexanaBinaryBreakpointProperties().also { it.registryId = registryId }
        runWriteAction { manager.addBreakpoint(xbpType(), properties) }

        closeAfterBatch(project)

        assertEquals("the XBreakpoints of the closed project", 1, manager.getBreakpoints(xbpType()).size)
    }

    private fun openProject(): Project {
        val project = PlatformTestUtil.loadAndOpenProject(settings.parent, testRootDisposable)
        project.service<XBreakpointMirror>()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        return project
    }

    /**
     * Closes the project after the step that the end of a batch queues, and before the events that this step queues. None of
     * them may run: the mirror logs a warning when it cannot reach the closed project.
     */
    private fun closeAfterBatch(project: Project, inBatch: () -> Unit = {}) {
        with(project.messageBus.syncPublisher(BatchUpdateListener.TOPIC)) {
            onBatchUpdateStarted()
            inBatch()
            onBatchUpdateFinished()
        }
        ApplicationManager.getApplication().invokeLater(
            { PlatformTestUtil.forceCloseProjectWithoutSaving(project) },
            ModalityState.nonModal(),
        )
        val warnings = mutableListOf<String>()
        val collectWarnings = object : LoggedErrorProcessor() {
            override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
                if (message.startsWith("XBreakpointMirror")) warnings += "$message: $t"
                return true
            }
        }
        LoggedErrorProcessor.executeWith<RuntimeException>(collectWarnings) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
        assertTrue("the project is closed", project.isDisposed)
        assertEquals("the warnings of the mirror", emptyList<String>(), warnings)
    }

    private fun xbpType() = XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(HexanaBinaryBreakpointType::class.java)

    // ---- Stores ----

    /** Three breakpoints in both stores and in both files. The second one is disabled. */
    private fun addThreeBreakpoints(project: Project): List<BinaryBreakpoint> {
        val registry = BinaryBreakpointRegistry.getInstance(project)
        for (offset in 1L..3L) assertTrue(registry.toggle(IDENTITY, anchor(offset), null))
        settle(project)
        XBreakpointMirror.getInstance(project).setEnabled(registry.breakpoints.value[1].id, false)
        val added = registry.breakpoints.value
        assertEquals(listOf(true, false, true), added.map { it.enabled })
        assertStores(project, added)
        PlatformTestUtil.saveProject(project, true)
        return added
    }

    private fun assertStores(project: Project, expected: List<BinaryBreakpoint>) {
        val registry = BinaryBreakpointRegistry.getInstance(project).breakpoints.value
        assertEquals("the registry", expected.sortedBy { it.id }, registry.sortedBy { it.id })
        assertEquals("the XBreakpoints", expected.associate { it.id to it.enabled }, xbps(project))
    }

    /** Waits until the mirror has worked off all changes: it handles them in order, and the last one here comes and goes. */
    private fun settle(project: Project) {
        val registry = BinaryBreakpointRegistry.getInstance(project)
        assertTrue(registry.toggle(IDENTITY, anchor(LAST_OFFSET), null))
        val last = registry.breakpoints.value.last().id
        fun isInIde() = findXbps(project).any { it.properties?.registryId == last }
        PlatformTestUtil.waitWithEventsDispatching("the mirror gets to the last change", { isInIde() }, 10)
        registry.remove(last)
        PlatformTestUtil.waitWithEventsDispatching("the mirror removes it again", { !isInIde() }, 10)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun anchor(offset: Long) =
        BinaryAnchor.Wasm(funcIdx = 0, byteOffset = offset, funcName = "f", instrOrdinal = offset.toInt())

    private fun BinaryBreakpoint.at(offset: Long) = copy(anchor = (anchor as BinaryAnchor.Wasm).copy(byteOffset = offset))

    // ---- Reload ----

    /**
     * Runs [change] on the files and waits until the platform has loaded the breakpoints again. [atTheEnd] runs within the event
     * that ends the reload, after the listener of the mirror.
     */
    private fun reload(project: Project, atTheEnd: () -> Unit = {}, change: () -> Unit) {
        val folder = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(settings) ?: error("no $settings")
        folder.children
        var isInBatch = false
        var hasRemovedBreakpoints = false
        var isReloaded = false
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(XBreakpointListener.TOPIC, object : XBreakpointListener<XBreakpoint<*>> {
            override fun breakpointRemoved(breakpoint: XBreakpoint<*>) {
                if (isInBatch && breakpoint.properties is HexanaBinaryBreakpointProperties) hasRemovedBreakpoints = true
            }
        })
        connection.subscribe(BatchUpdateListener.TOPIC, object : BatchUpdateListener {
            override fun onBatchUpdateStarted() {
                isInBatch = true
            }

            override fun onBatchUpdateFinished() {
                isInBatch = false
                if (!hasRemovedBreakpoints || isReloaded) return
                isReloaded = true
                atTheEnd()
            }
        })

        change()
        VfsUtil.markDirtyAndRefresh(false, true, true, folder)
        PlatformTestUtil.waitWithEventsDispatching("the platform loads the breakpoints again", { isReloaded }, 10)
        connection.disconnect()
        settle(project)
    }

    // ---- Files ----

    private fun editWorkspace(change: (Element) -> Unit) = edit(workspace, "XDebuggerManager", change)

    private fun edit(file: Path, componentName: String, change: (Element) -> Unit) {
        val root = JDOMUtil.load(file)
        val component = root.getChildren("component").single { it.getAttributeValue("name") == componentName }
        val before = JDOMUtil.writeElement(component)
        change(component)
        assertFalse("the component $componentName has changed", before == JDOMUtil.writeElement(component))
        file.writeText(JDOMUtil.writeElement(root))
    }

    private fun changeTimeStamps(component: Element) {
        for (row in component.rows()) with(row.option("timeStamp")) {
            setAttribute("value", (getAttributeValue("value").toInt() + 100).toString())
        }
    }

    private fun Element.rows(): List<Element> = getChild("breakpoint-manager").getChild("breakpoints").getChildren("breakpoint")
        .filter { it.getAttributeValue("type") == HexanaBinaryBreakpointType.ID }

    private fun Element.row(id: String) = rows().single { it.getChild("properties").getAttributeValue("registryId") == id }

    private fun Element.entry(id: String) =
        option("entries").getChildren("BinaryBreakpointEntry").single { it.option("id").getAttributeValue("value") == id }

    private fun Element.option(name: String) = getChildren("option").single { it.getAttributeValue("name") == name }

    private companion object {
        const val ADDED = "7dfae90d-c360-4e0d-ae44-5dd24ff82117"
        const val LAST_OFFSET = 1000L
        val IDENTITY = BinaryIdentity(contentSha256 = "reload-test", elfBuildId = null)
    }
}
