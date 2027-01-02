package org.jetbrains.hexana.breakpoints

import com.intellij.configurationStore.BatchUpdateListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointListener
import org.jdom.Element
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BreakpointMaterializer
import org.jetbrains.hexana.shared.MaterializationResult
import org.jetbrains.hexana.shared.MaterializationState
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** The registry (gutter, debugger) and the XBreakpoint (dialog) always show the same breakpoint. */
class XBreakpointMirrorTest : BreakpointMirrorTestCase() {

    // ---- Menu ----

    /** No event is dispatched between the call and the check. */
    fun testMenuDisableAndEnable() {
        val id = addMirrored()
        val other = addMirrored()

        mirror.setEnabled(id, false)
        assertBoth(id, enabled = false)
        assertBoth(other, enabled = true)

        mirror.setEnabled(id, true)
        assertBoth(id, enabled = true)
        settle()
        assertBoth(id, enabled = true)
    }

    fun testRemoveFromMenu() {
        val id = addMirrored()
        val other = addMirrored()

        mirror.remove(id)

        assertNull(entryOrNull(id))
        assertNull(xbpOrNull(id))
        settle()
        assertNull("it is not created again", entryOrNull(id) ?: xbpOrNull(id))
        assertBoth(other, enabled = true)
    }

    fun testUnknownId_doesNothing() {
        val id = addMirrored()
        mirror.setEnabled("no such breakpoint", false)
        mirror.remove("no such breakpoint")
        settle()
        assertBoth(id, enabled = true)
        assertEquals(1, registry.breakpoints.value.size)
    }

    // ---- Dialog ----

    fun testDialogChangeReachesRegistry() {
        val id = addMirrored()

        xbp(id).isEnabled = false
        assertBoth(id, enabled = false)
        xbp(id).isEnabled = true
        assertBoth(id, enabled = true)

        manager.removeBreakpoint(xbp(id))
        assertNull(entryOrNull(id))
        settle()
        assertNull("it is not created again", entryOrNull(id) ?: xbpOrNull(id))
    }

    // ---- Changes before the events have run ----

    fun testChangeBeforeMirrorExists() {
        val disabled = toggleNew()
        val removed = toggleNew()
        assertNull("the XBreakpoint does not exist yet", xbpOrNull(disabled))

        mirror.setEnabled(disabled, false)
        mirror.remove(removed)
        assertFalse(entry(disabled).enabled)
        assertNull(entryOrNull(removed))

        settle()
        assertBoth(disabled, enabled = false)
        assertNull("a removed breakpoint is not created", entryOrNull(removed) ?: xbpOrNull(removed))
    }

    fun testStaleAndOldSnapshot() {
        val stale = addMirrored()
        registry.markStale(stale)
        settle()
        assertBoth(stale, enabled = false)

        val id = addMirrored()
        assertMenuWinsOverEarlierChange(id, menu = true)
        registry.setEnabled(id, false)
        settle()
        assertBoth(id, enabled = false)
        assertMenuWinsOverEarlierChange(id, menu = false)
    }

    /** The registry gets the opposite value first, and the mirror has not applied it when the menu sets [menu]. */
    private fun assertMenuWinsOverEarlierChange(id: String, menu: Boolean) {
        registry.setEnabled(id, !menu)
        // The flow of the registry gets its value on another thread. Without the pause the last value may be all it sees.
        Thread.sleep(SNAPSHOT_MS)
        mirror.setEnabled(id, menu)
        assertBoth(id, menu)

        val later = CopyOnWriteArrayList<Boolean>()
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(XBreakpointListener.TOPIC, object : XBreakpointListener<XBreakpoint<*>> {
            override fun breakpointChanged(breakpoint: XBreakpoint<*>) {
                if ((breakpoint.properties as? HexanaBinaryBreakpointProperties)?.registryId == id) later += breakpoint.isEnabled
            }
        })
        settle()
        connection.disconnect()
        assertBoth(id, menu)
        assertFalse("the earlier value came back for a moment: $later", !menu in later)
    }

    // ---- Threads ----

    /** The test keeps the EDT for itself. A listener that waits for it never comes back. */
    fun testChangeOffEdtDoesNotWaitForEdt() {
        val disabled = addMirrored()
        val removed = addMirrored()
        val disabledXbp = xbp(disabled)
        val removedXbp = xbp(removed)

        ApplicationManager.getApplication().executeOnPooledThread {
            disabledXbp.isEnabled = false
            manager.removeBreakpoint(removedXbp)
        }.get(10, TimeUnit.SECONDS)

        assertFalse("the change is in the registry before any event has run", entry(disabled).enabled)
        assertNull(entryOrNull(removed))
        settle()
        assertBoth(disabled, enabled = false)
        assertNull(entryOrNull(removed) ?: xbpOrNull(removed))
    }

    // ---- Start of the IDE ----

    /**
     * The stores are made different by a change in the registry whose events have not run, as if its file had changed while the
     * project was closed. The registry wins.
     */
    fun testStartup() {
        val offInIde = addMirrored()
        xbp(offInIde).isEnabled = false
        val onInIde = addMirrored()
        val staleOff = addMirrored()
        val staleOn = addMirrored()
        registry.markStale(staleOn)
        settle()
        xbp(staleOn).isEnabled = true
        settle()

        registry.setEnabled(offInIde, true)
        registry.setEnabled(onInIde, false)
        registry.markStale(staleOff)
        assertFalse(xbp(offInIde).isEnabled)
        assertTrue(xbp(onInIde).isEnabled)
        assertTrue(xbp(staleOff).isEnabled)

        reconcileEnabled(registry, xbps())

        fun assertReconciled() {
            assertBoth(offInIde, enabled = true)
            assertBoth(onInIde, enabled = false)
            assertBoth(staleOff, enabled = false)
            assertBoth(staleOn, enabled = true)
            assertTrue(entry(staleOff).stale && entry(staleOn).stale)
        }
        assertReconciled()
        settle()
        assertReconciled()
    }

    /**
     * A disabled XBreakpoint without the marker is the user's choice from an older version, but not if its entry is stale:
     * Hexana itself disables such a breakpoint, so the registry wins.
     */
    fun testStartup_staleEntryWins() {
        val id = addMirrored()
        registry.markStale(id)
        settle()
        xbp(id).isEnabled = true
        settle()
        registry.setEnabled(id, false)
        settle()
        assertBoth(id, enabled = false)
        xbp(id).properties.enabledInSync = false
        registry.setEnabled(id, true)
        assertFalse(xbp(id).isEnabled)

        reconcileEnabled(registry, xbps())

        assertBoth(id, enabled = true)
        assertTrue(entry(id).stale)
    }

    // ---- Reload of workspace.xml ----

    /**
     * The first reload drops the XBreakpoint, so the mirror queues its creation. Before that runs, a second reload brings the
     * XBreakpoint back.
     */
    fun testSecondReloadWhileCreationIsQueued() {
        val without = storedXbps()
        val id = addMirrored()
        val with = storedXbps()

        reload { loadXbps(without) }
        afterQueuedEvents {
            assertEquals("the creation has not run yet", emptyList<String>(), xbpIds())
            reload { loadXbps(with) }
        }

        assertEquals("one XBreakpoint for the breakpoint", listOf(id), xbpIds())
        assertBoth(id, enabled = true)
    }

    /**
     * The first reload brings an XBreakpoint without a registry entry, so the mirror queues its removal. Before that runs, a
     * second reload of both files brings the entry, and a new object for the XBreakpoint.
     */
    fun testSecondReloadWhileRemovalIsQueued() = checkEntryComesBackWhileRemovalIsQueued { stored -> loadXbps(stored) }

    /** The same, but only the file of the registry changes the second time, so the XBreakpoint is still the same object. */
    fun testRegistryReloadWhileRemovalIsQueued() = checkEntryComesBackWhileRemovalIsQueued { }

    private fun checkEntryComesBackWhileRemovalIsQueued(secondLoad: (Element) -> Unit) {
        val id = addMirrored()
        val stored = storedXbps()
        val entry = entry(id)
        mirror.remove(id)
        settle()

        reload { loadXbps(stored) }
        afterQueuedEvents {
            assertEquals("the removal has not run yet", listOf(id), xbpIds())
            reload {
                registry.loadState(
                    BinaryBreakpointRegistryState().apply { entries = mutableListOf(BinaryBreakpointEntry.fromBinaryBreakpoint(entry)) }
                )
                secondLoad(stored)
            }
        }

        assertEquals("the registry", listOf(entry), registry.breakpoints.value)
        assertEquals("the XBreakpoints", listOf(id), xbpIds())
        assertBoth(id, enabled = true)
    }

    /** The mirror can be created within a reload, and then sees only its end. The next reload must still count as one. */
    fun testEndOfReloadWithoutStart() {
        val id = addMirrored()
        batchUpdates.onBatchUpdateFinished()

        reload { loadXbps(storedXbps()) }
        settle()

        assertEquals(listOf(id), xbpIds())
        assertBoth(id, enabled = true)
    }

    private val batchUpdates get() = project.messageBus.syncPublisher(BatchUpdateListener.TOPIC)

    /** The events that the platform sends around a reload, without the files. */
    private fun reload(load: () -> Unit) {
        batchUpdates.onBatchUpdateStarted()
        try {
            load()
        } finally {
            batchUpdates.onBatchUpdateFinished()
        }
    }

    /** Runs [action] after the events that are queued now, but before those that they queue. Then works off all of them. */
    private fun afterQueuedEvents(action: () -> Unit) {
        var result: Result<Unit>? = null
        ApplicationManager.getApplication().invokeLater({ result = runCatching(action) }, ModalityState.nonModal())
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        (result ?: error("the action has not run")).getOrThrow()
        settle()
    }

    private fun xbpIds(): List<String> = xbps().map { it.properties?.registryId.orEmpty() }.sorted()

    // ---- Debug session ----

    fun testReloadDuringSession() {
        val coordinator = project.service<BreakpointMaterializationCoordinator>()
        val debugger = SetBreakpoints()
        val id = addMirrored()
        val session = MaterializationSession(SESSION, identity, launchedPath = null, materializer = debugger, rehomer = null)
        try {
            assertTrue(
                ApplicationManager.getApplication()
                    .executeOnPooledThread(Callable { coordinator.sessionStartedAndAwaitInitialPush(session, 5_000) })
                    .get(10, TimeUnit.SECONDS)
            )
            assertEquals(listOf("set"), debugger.callsFor(id))

            reload { loadXbps(storedXbps()) }
            settle()
            // The debugger gets its calls on another thread. After a call for a later breakpoint, those of the reload are over.
            val later = addMirrored()
            waitFor("the debugger sets a later breakpoint") { later in debugger.ids }
            assertEquals("the reload does not reach the debugger", listOf("set"), debugger.callsFor(id))
            assertBoth(id, enabled = true)

            manager.removeBreakpoint(xbp(id))
            waitFor("the debugger removes it") { debugger.ids == setOf(later) && id !in coordinator.states.value }
            assertEquals(listOf("set", "remove"), debugger.callsFor(id))
        } finally {
            coordinator.sessionEnded(SESSION)
            waitFor("the session is over") { coordinator.states.value.isEmpty() }
        }
    }

    fun testMenuDuringSession() {
        val coordinator = project.service<BreakpointMaterializationCoordinator>()
        val debugger = SetBreakpoints()
        val id = addMirrored()
        val session = MaterializationSession(SESSION, identity, launchedPath = null, materializer = debugger, rehomer = null)
        try {
            assertTrue(
                ApplicationManager.getApplication()
                    .executeOnPooledThread(Callable { coordinator.sessionStartedAndAwaitInitialPush(session, 5_000) })
                    .get(10, TimeUnit.SECONDS)
            )
            assertEquals(setOf(id), debugger.ids)

            mirror.setEnabled(id, false)
            waitFor("the debugger removes it") { debugger.ids.isEmpty() && id !in coordinator.states.value }

            mirror.setEnabled(id, true)
            waitFor("the debugger sets it again") { coordinator.states.value[id]?.state == MaterializationState.VERIFIED }
            assertEquals(setOf(id), debugger.ids)

            mirror.remove(id)
            waitFor("the debugger removes it for good") { debugger.ids.isEmpty() && id !in coordinator.states.value }
        } finally {
            coordinator.sessionEnded(SESSION)
            waitFor("the session is over") { coordinator.states.value.isEmpty() }
        }
    }

    /** A debugger that sets and removes every breakpoint at once. */
    private class SetBreakpoints : BreakpointMaterializer {
        override val runtimeName = "test"
        private val set = ConcurrentHashMap.newKeySet<String>()
        private val calls = CopyOnWriteArrayList<Pair<String, String>>()
        val ids: Set<String> get() = set.toSet()

        fun callsFor(id: String): List<String> = calls.filter { it.first == id }.map { it.second }

        override suspend fun materialize(bp: BinaryBreakpoint, report: (MaterializationResult) -> Unit) {
            calls += bp.id to "set"
            set += bp.id
            report(MaterializationResult.Verified)
        }

        override suspend fun dematerialize(bp: BinaryBreakpoint) {
            calls += bp.id to "remove"
            set -= bp.id
        }
    }

    private companion object {
        const val SESSION = "mirror-test-session"
        const val SNAPSHOT_MS = 200L
    }
}
