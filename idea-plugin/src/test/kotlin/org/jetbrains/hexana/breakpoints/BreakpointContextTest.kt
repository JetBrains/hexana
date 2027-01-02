package org.jetbrains.hexana.breakpoints

import com.intellij.configurationStore.BatchUpdateListener
import com.intellij.openapi.vcs.BranchChangeListener
import com.intellij.openapi.vcs.VcsConfiguration
import com.intellij.tasks.context.WorkingContextManager
import com.intellij.testFramework.PlatformTestUtil
import org.jdom.Element
import org.jdom.filter.ElementFilter

/**
 * On a branch switch the platform saves the breakpoints of the old branch and replaces them by those saved for the new one.
 * Switching a task does the same. The platform's own classes do this here. Only the events of the version control are sent by
 * the tests.
 */
class BreakpointContextTest : BreakpointMirrorTestCase() {

    private val contexts get() = WorkingContextManager.getInstance(project)

    override fun setUp() {
        super.setUp()
        contexts.enableUntil(testRootDisposable)
        deleteSavedContexts()
        assertTrue("the platform restores contexts on a branch switch", VcsConfiguration.getInstance(project).RELOAD_CONTEXT)
    }

    override fun tearDown() {
        try {
            deleteSavedContexts()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /** A control that passes without the fix too, because the first switch to a new branch only saves the context of the old one. */
    fun testSwitchToNewBranch_keepsBreakpoints() {
        addMirrored()
        mirror.setEnabled(addMirrored(), false)
        settle()
        val expected = registry.breakpoints.value

        switchToNewBranch("a", "b")

        assertEquals("the registry", expected, registry.breakpoints.value)
        assertDialogAgrees()
    }

    fun testSwitchThereAndBack_keepsBreakpoints() {
        val on = addMirrored()
        val off = addMirrored()
        val disabledOnB = addMirrored()
        mirror.setEnabled(off, false)
        settle()
        switchToNewBranch("a", "b")
        val addedOnB = addMirrored()
        mirror.setEnabled(disabledOnB, false)
        settle()
        val expected = registry.breakpoints.value
        assertEquals(
            mapOf(on to true, off to false, disabledOnB to false, addedOnB to true),
            expected.associate { it.id to it.enabled },
        )

        for ((from, to) in listOf("b" to "a", "a" to "b")) {
            replaceBreakpoints { publishSwitch(from, to) }
            settle()
            // The entries are compared as a whole, so their anchors too.
            assertEquals("the registry after $from -> $to", expected, registry.breakpoints.value)
            assertDialogAgrees()
        }
    }

    fun testRemovedOnOtherBranch_staysRemoved() {
        val removed = addMirrored()
        val kept = addMirrored()
        switchToNewBranch("a", "b")
        manager.removeBreakpoint(xbp(removed))
        settle()

        replaceBreakpoints { publishSwitch("b", "a") }
        settle()

        assertOnly(kept)
    }

    /** Both removals come before any event that the switch has queued. */
    fun testRemovalRightAfterSwitch() {
        val inDialog = addMirrored()
        val inMenu = addMirrored()
        val kept = addMirrored()
        switchToNewBranch("a", "b")

        replaceBreakpoints { publishSwitch("b", "a") }
        manager.removeBreakpoint(xbp(inDialog))
        mirror.remove(inMenu)
        settle()

        assertOnly(kept)
    }

    /** An older version of Hexana has no part in the context that it saved. */
    fun testContextWithoutHexanaElement_clearAndLoad() {
        val inContext = addMirrored()
        val saved = saveContext()
        saved.removeChild("hexanaBinaryBreakpoints")
        val later = addMirrored()

        replaceBreakpoints {
            contexts.clearContext()
            contexts.loadContext(saved)
        }
        settle()

        assertOnly(inContext, later)
    }

    /** A task switch loads a context without clearing first if the user has chosen so. */
    fun testLoadWithoutClear_keepsBreakpoints() {
        val inContext = addMirrored()
        val saved = saveContext()
        val later = addMirrored()

        replaceBreakpoints { contexts.loadContext(saved) }
        settle()

        assertOnly(inContext, later)
    }

    /** The context can be much older than the registry, and an older version saved no marker. */
    fun testContextWithOldDisabledState_registryWins() {
        val id = addMirrored()
        val saved = savedByOlderVersionWhenDisabled(id, ::saveContext)

        replaceBreakpoints {
            contexts.clearContext()
            contexts.loadContext(saved)
        }
        settle()

        assertOnly(id)
    }

    /** The restore waits for the end of the batch update. */
    fun testContextWithOldDisabledState_withinBatchUpdate_registryWins() {
        val id = addMirrored()
        val saved = savedByOlderVersionWhenDisabled(id, ::saveContext)

        batchUpdate {
            replaceBreakpoints {
                contexts.clearContext()
                contexts.loadContext(saved)
            }
        }
        settle()

        assertOnly(id)
    }

    /** The rule of a reload of `workspace.xml` is back once a context change is over. */
    fun testReloadAfterContextChange_oldDisabledStateWins() {
        val id = addMirrored()
        val stored = savedByOlderVersionWhenDisabled(id, ::storedXbps)
        val saved = saveContext()
        replaceBreakpoints {
            contexts.clearContext()
            contexts.loadContext(saved)
        }
        settle()

        batchUpdate { replaceBreakpoints { loadXbps(stored) } }
        settle()

        assertBoth(id, enabled = false)
    }

    // ---- Contexts ----

    private fun deleteSavedContexts() {
        // The file is in the settings folder of the IDE and survives a test run.
        contexts.contextFile.delete()
    }

    private fun saveContext(): Element = Element("context").also(contexts::saveContext)

    /**
     * What [save] returns while the breakpoint is disabled, without the marker that an older version did not write. The
     * breakpoint is enabled again afterwards.
     */
    private fun savedByOlderVersionWhenDisabled(id: String, save: () -> Element): Element {
        mirror.setEnabled(id, false)
        settle()
        val saved = save()
        saved.removeChild("hexanaBinaryBreakpoints")
        val properties = saved.getDescendants(ElementFilter("properties")).asSequence().map { it as Element }
            .single { it.getAttributeValue("registryId") == id }
        assertTrue("the marker is removed", properties.removeAttribute("enabledInSync"))
        mirror.setEnabled(id, true)
        settle()
        return saved
    }

    private fun batchUpdate(change: () -> Unit) {
        val publisher = project.messageBus.syncPublisher(BatchUpdateListener.TOPIC)
        publisher.onBatchUpdateStarted()
        try {
            change()
        } finally {
            publisher.onBatchUpdateFinished()
        }
    }

    /** No context is saved for [to] yet, so the platform only saves that of [from]. */
    private fun switchToNewBranch(from: String, to: String) {
        publishSwitch(from, to)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        settle()
    }

    /** The events of a switch in the order in which the version control sends them. */
    private fun publishSwitch(from: String, to: String) {
        val publisher = project.messageBus.syncPublisher(BranchChangeListener.VCS_BRANCH_CHANGED)
        publisher.branchWillChange(from)
        publisher.branchHasChanged(to)
    }

    /**
     * Runs [change] and checks that the platform has removed the XBreakpoints and added those of a context before it returns.
     * Otherwise a test could pass because nothing has happened.
     */
    private fun replaceBreakpoints(change: () -> Unit) {
        val before = xbps().toList()
        change()
        val after = xbps()
        assertTrue("the platform has loaded XBreakpoints from the context", after.isNotEmpty())
        assertTrue("the platform has removed the old XBreakpoints", after.none { new -> before.any { it === new } })
    }

    // ---- Stores ----

    private fun assertDialogAgrees() = assertEquals(
        "the XBreakpoints",
        registry.breakpoints.value.map { it.id to it.enabled }.sortedBy { it.first },
        xbps().map { it.properties.registryId to it.isEnabled }.sortedBy { it.first },
    )

    /** Both stores have exactly these breakpoints, all enabled. */
    private fun assertOnly(vararg ids: String) {
        assertEquals("the registry", ids.associateWith { true }, registry.breakpoints.value.associate { it.id to it.enabled })
        assertDialogAgrees()
    }
}
