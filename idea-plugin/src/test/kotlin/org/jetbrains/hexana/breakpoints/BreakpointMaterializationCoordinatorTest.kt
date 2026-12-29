package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.hexana.run.eventually
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.BreakpointMaterializer
import org.jetbrains.hexana.shared.MaterializationResult
import org.jetbrains.hexana.shared.MaterializationState
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Tests the real [BreakpointMaterializationCoordinator] with the real registry. The older `MaterializationCoordinatorTest`
 * runs a copy of the coordinator's loop, not this class, so it cannot notice a defect here.
 *
 * Every session has the normal deadline of 10 s, and every wait here is shorter. A change that waits for the deadline fails.
 */
class BreakpointMaterializationCoordinatorTest : BasePlatformTestCase() {

    private val identity = BinaryIdentity(contentSha256 = "coordinator-test", elfBuildId = null)
    private val coordinator get() = project.service<BreakpointMaterializationCoordinator>()
    private val registry get() = BinaryBreakpointRegistry.getInstance(project)
    private val debugger = FakeDebugger()

    override fun setUp() {
        super.setUp()
        registry.loadState(BinaryBreakpointRegistryState())
    }

    override fun tearDown() {
        try {
            debugger.gate = null
            coordinator.sessionEnded(SESSION)
            coordinator.sessionEnded(SECOND_SESSION)
            eventually("the session is over") { coordinator.states.value.isEmpty() }
            registry.loadState(BinaryBreakpointRegistryState())
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    // ---- Changes during the session ----

    fun testRemovedBreakpoint_isRemovedFromTheDebugger() {
        val removed = addBreakpoint(0x10)
        val kept = addBreakpoint(0x20)
        assertTrue(startSession())
        registry.remove(removed)
        eventually("the removal reaches the debugger") { debugger.calls("remove", removed) == 1 }
        eventually("the state is gone") { removed !in coordinator.states.value }
        eventually("only the other breakpoint is left") { debugger.active == setOf(kept) }
    }

    fun testDisabledBreakpoint_isRemovedFromTheDebugger() {
        val bp = addBreakpoint(0x10)
        assertTrue(startSession())
        registry.setEnabled(bp, false)
        eventually("the removal reaches the debugger") { debugger.active.isEmpty() }
        assertEquals(1, debugger.calls("remove", bp))
    }

    fun testBreakpointAddedRightAfterThePush_doesNotWaitForTheDeadline() {
        assertTrue(startSession())
        val bp = addBreakpoint(0x10)
        eventually("the breakpoint is set") { coordinator.states.value[bp]?.state == MaterializationState.VERIFIED }
        assertEquals(1, debugger.calls("set", bp))
    }

    fun testAddedBreakpoint_isPendingUntilTheDebuggerAnswers() {
        assertTrue(startSession())
        val gate = CompletableDeferred<Unit>()
        debugger.gate = gate
        val bp = addBreakpoint(0x10)
        eventually("the breakpoint is pending") { coordinator.states.value[bp]?.state == MaterializationState.PENDING }
        gate.complete(Unit)
        eventually("the breakpoint is set") { coordinator.states.value[bp]?.state == MaterializationState.VERIFIED }
    }

    fun testQuickDisableAndEnable_endsInTheLastState() {
        val bp = addBreakpoint(0x10)
        assertTrue(startSession())
        debugger.delayMs = 150

        registry.setEnabled(bp, false)
        registry.setEnabled(bp, true)
        assertSettles("set", setOf(bp))
        assertEquals(MaterializationState.VERIFIED, coordinator.states.value[bp]?.state)

        registry.setEnabled(bp, false)
        registry.setEnabled(bp, true)
        registry.setEnabled(bp, false)
        assertSettles("removed", emptySet())
        assertFalse(bp in coordinator.states.value)
    }

    /** A change that arrives while the debugger is still busy with the opposite one. */
    fun testEnableDuringASlowRemoval_endsWithTheBreakpointSet() {
        val bp = addBreakpoint(0x10)
        assertTrue(startSession())
        debugger.delayMs = 300
        registry.setEnabled(bp, false)
        eventually("the removal has started") { debugger.calls("remove", bp) == 1 }
        registry.setEnabled(bp, true)
        assertSettles("set", setOf(bp))
        assertEquals(MaterializationState.VERIFIED, coordinator.states.value[bp]?.state)
    }

    // ---- Nothing is set twice ----

    fun testUnrelatedChange_doesNotSetABreakpointAgain() {
        val bp = addBreakpoint(0x10)
        assertTrue(startSession())
        val other = addBreakpoint(0x20)
        eventually("the other breakpoint is set") { other in debugger.active }
        registry.remove(other)
        eventually("the other breakpoint is removed") { other !in debugger.active }
        assertEquals(1, debugger.calls("set", bp))
    }

    /**
     * LLDB got the command, only its answer is late. Setting the breakpoint again would leave a second one in LLDB that
     * nobody removes.
     */
    fun testLateAnswer_isNotAnsweredWithASecondBreakpoint() {
        val bp = addBreakpoint(0x10)
        debugger.result = MaterializationResult.Failed("LLDB did not answer in time")
        assertTrue(startSession())
        assertEquals(MaterializationState.FAILED, coordinator.states.value[bp]?.state)

        debugger.result = MaterializationResult.Verified
        val other = addBreakpoint(0x20)
        eventually("the other breakpoint is set") { coordinator.states.value[other]?.state == MaterializationState.VERIFIED }
        assertEquals(1, debugger.calls("set", bp))

        debugger.report(bp, MaterializationResult.Verified)
        eventually("the late answer counts") { coordinator.states.value[bp]?.state == MaterializationState.VERIFIED }
        assertEquals(1, debugger.calls("set", bp))
    }

    // ---- Waiting for the first pass ----

    fun testAwait_tellsWhetherThePassFinished() {
        addBreakpoint(0x10)
        val gate = CompletableDeferred<Unit>()
        debugger.gate = gate
        assertFalse("the debugger is still busy", startSession(timeoutMs = 200))
        gate.complete(Unit)
        assertTrue("a new session finishes", startSession(SECOND_SESSION))
    }

    fun testAwait_isTrueForARejectedBreakpoint() {
        addBreakpoint(0x10)
        debugger.result = MaterializationResult.Failed("error: boom")
        assertTrue(startSession())
    }

    // ---- After the end ----

    fun testEndOfTheSession_removesEachBreakpointOnce_andStopsObserving() {
        val removedEarlier = addBreakpoint(0x10)
        val bp = addBreakpoint(0x20)
        assertTrue(startSession())
        registry.remove(removedEarlier)
        eventually("the removal reaches the debugger") { debugger.calls("remove", removedEarlier) == 1 }

        coordinator.sessionEnded(SESSION)
        eventually("the rest is removed") { debugger.active.isEmpty() }
        val callsAtTheEnd = debugger.log.toList()
        addBreakpoint(0x30)
        registry.setEnabled(bp, false)
        debugger.report(bp, MaterializationResult.Verified)
        Thread.sleep(SETTLE_MS)
        assertEquals(callsAtTheEnd, debugger.log.toList())
        assertEquals(1, debugger.calls("remove", removedEarlier))
        assertEquals("a late report is ignored", emptyMap<String, SessionBreakpointState>(), coordinator.states.value)
    }

    fun testLateReport_forARemovedBreakpoint_isIgnored() {
        val bp = addBreakpoint(0x10)
        assertTrue(startSession())
        registry.remove(bp)
        eventually("the removal reaches the debugger") { debugger.calls("remove", bp) == 1 }
        eventually("the state is gone") { bp !in coordinator.states.value }
        debugger.report(bp, MaterializationResult.Verified)
        Thread.sleep(SETTLE_MS)
        assertFalse(bp in coordinator.states.value)
    }

    fun testNextSession_takesOver() {
        assertTrue(startSession())
        val second = FakeDebugger()
        assertTrue(startSession(SECOND_SESSION, second))
        val bp = addBreakpoint(0x10)
        eventually("the second session gets the breakpoint") { bp in second.active }
        Thread.sleep(SETTLE_MS)
        assertEquals("the first one does not", 0, debugger.calls("set", bp))
        assertEquals(1, second.calls("set", bp))
    }

    private fun addBreakpoint(offset: Long): String =
        registry.add(identity, BinaryAnchor.Wasm(funcIdx = 0, byteOffset = offset, funcName = "f", instrOrdinal = offset.toInt()), null).id

    private fun startSession(id: String = SESSION, debugger: FakeDebugger = this.debugger, timeoutMs: Long = 5_000): Boolean {
        val session = MaterializationSession(id, identity, launchedPath = null, materializer = debugger, rehomer = null)
        return ApplicationManager.getApplication()
            .executeOnPooledThread(Callable { coordinator.sessionStartedAndAwaitInitialPush(session, timeoutMs) })
            .get(10, TimeUnit.SECONDS)
    }

    /** The debugger has exactly the [expected] breakpoints, and that does not change any more. */
    private fun assertSettles(what: String, expected: Set<String>) {
        var since = System.nanoTime()
        var last = debugger.log.size
        eventually("the breakpoint is $what", timeoutMs = 5_000) {
            if (debugger.log.size != last || debugger.isBusy) {
                last = debugger.log.size
                since = System.nanoTime()
            }
            debugger.active == expected && System.nanoTime() - since > SETTLE_MS * 1_000_000
        }
    }

    /** Remembers which breakpoints are set, and can be slow or block. */
    private class FakeDebugger : BreakpointMaterializer {
        override val runtimeName = "test"
        val log = CopyOnWriteArrayList<Pair<String, String>>()
        private val set = ConcurrentHashMap.newKeySet<String>()
        private val reports = ConcurrentHashMap<String, (MaterializationResult) -> Unit>()

        @Volatile
        var delayMs = 0L

        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        @Volatile
        var result: MaterializationResult = MaterializationResult.Verified

        @Volatile
        var isBusy = false
            private set

        val active: Set<String> get() = set.toSet()

        fun calls(kind: String, id: String) = log.count { it == kind to id }

        fun report(id: String, result: MaterializationResult) = reports.getValue(id)(result)

        override suspend fun materialize(bp: BinaryBreakpoint, report: (MaterializationResult) -> Unit) {
            reports[bp.id] = report
            work("set", bp)
            set += bp.id
            report(result)
        }

        override suspend fun dematerialize(bp: BinaryBreakpoint) {
            work("remove", bp)
            set -= bp.id
        }

        private suspend fun work(kind: String, bp: BinaryBreakpoint) {
            isBusy = true
            log += kind to bp.id
            gate?.await()
            Thread.sleep(delayMs)
            isBusy = false
        }
    }

    private companion object {
        const val SESSION = "coordinator-test-1"
        const val SECOND_SESSION = "coordinator-test-2"
        const val SETTLE_MS = 500L
    }
}
