package org.jetbrains.hexana.breakpoints

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.hexana.HexanaLog
import org.jetbrains.hexana.HexanaService
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.BreakpointMaterializer
import org.jetbrains.hexana.shared.MaterializationResult
import org.jetbrains.hexana.shared.MaterializationState

/** Per-breakpoint state within the current debug session. */
data class SessionBreakpointState(val state: MaterializationState, val detail: String?)

/** The binary identity and anchor of the instruction the debugger is currently paused at. */
data class BinaryExecutionPosition(val identity: BinaryIdentity, val anchor: BinaryAnchor)

/** Describes one active debug session. */
class MaterializationSession(
    val sessionId: String,
    val identity: BinaryIdentity,
    val launchedPath: String?,
    val materializer: BreakpointMaterializer,
    val rehomer: AnchorRehomer?,
    /** Milliseconds to wait for adapters to respond before declaring FAILED. Overridable in tests. */
    val deadlineMs: Long = 10_000L,
)

/**
 * Coordinates binary breakpoint lifecycle across debug sessions.
 *
 * Exactly one session may be active at a time. On [sessionStarted]:
 *   1. Exact-identity breakpoints are selected from the registry.
 *   2. Path-but-different-identity breakpoints are rehomed or marked stale.
 *   3. Every enabled non-stale breakpoint is materialized via the session's materializer.
 *   4. From then on, changes in the registry are applied one after another.
 *   5. After [MaterializationSession.deadlineMs], any still-PENDING bp becomes FAILED.
 *   6. One notification summarizes the outcome.
 *
 * On [sessionEnded], all bps are dematerialized (best-effort) and state is cleared.
 */
@Service(Service.Level.PROJECT)
final class BreakpointMaterializationCoordinator(private val project: Project) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards [activeSession], its breakpoints and the writes to [_states]. Never held while a materializer is called. */
    private val lock = Any()

    /** A breakpoint that was given to the materializer. Enabling it again makes a new one. */
    private class Materialized(val bp: BinaryBreakpoint)

    private class ActiveSession(val session: MaterializationSession) {
        lateinit var job: Job

        /** By [BinaryBreakpoint.id]. A failed breakpoint stays here: the debugger may still answer, so it is not set again. */
        val materialized = LinkedHashMap<String, Materialized>()
    }

    private val _states = MutableStateFlow<Map<String, SessionBreakpointState>>(emptyMap())
    val states: StateFlow<Map<String, SessionBreakpointState>> = _states.asStateFlow()

    private val _executionPosition = MutableStateFlow<BinaryExecutionPosition?>(null)
    val executionPosition: StateFlow<BinaryExecutionPosition?> = _executionPosition.asStateFlow()

    private var activeSession: ActiveSession? = null

    fun sessionStarted(session: MaterializationSession): CompletableDeferred<Unit> {
        val initialPushDone = CompletableDeferred<Unit>()
        val started = ActiveSession(session)
        started.job = scope.launch(start = CoroutineStart.LAZY) { runSession(started, initialPushDone) }
        // Nobody has to wait for a session that was stopped, replaced or has failed.
        started.job.invokeOnCompletion { cause ->
            if (cause == null || cause is CancellationException) {
                initialPushDone.complete(Unit)
            } else {
                initialPushDone.completeExceptionally(IllegalStateException("The breakpoint session failed", cause))
            }
        }
        val previous = synchronized(lock) {
            _states.value = emptyMap()
            activeSession.also { activeSession = started }
        }
        previous?.job?.cancel()
        started.job.start()
        return initialPushDone
    }

    /**
     * Starts the session like [sessionStarted] and blocks until the initial materialization
     * pass has pushed every eligible breakpoint to the adapter (or [timeoutMs] elapses).
     *
     * Debug processes attached to a frozen target MUST use this variant and only resume the
     * target afterwards; otherwise fast firmware (hello_world reaches idle in well under a
     * millisecond of emulated time) runs past every breakpoint before it is inserted.
     * Call from a pooled thread, never the EDT.
     *
     * @return `true` if the pass finished within [timeoutMs] and the session is still active. A rejected breakpoint
     * does not make it `false`.
     * @throws IllegalStateException if the session failed before the pass finished.
     */
    fun sessionStartedAndAwaitInitialPush(session: MaterializationSession, timeoutMs: Long = 10_000): Boolean {
        val done = sessionStarted(session)
        val finished = runBlocking { withTimeoutOrNull(timeoutMs) { done.await() } } != null
        return finished && synchronized(lock) { activeSession?.session === session }
    }

    fun sessionEnded(sessionId: String) {
        val ended = synchronized(lock) {
            val active = activeSession?.takeIf { it.session.sessionId == sessionId } ?: return
            activeSession = null
            _states.value = emptyMap()
            _executionPosition.value = null
            active
        }
        ended.job.cancel()
        scope.launch {
            // A change that is under way finishes first, so that its breakpoint is removed too.
            ended.job.join()
            for (materialized in ended.materialized.values) dematerialize(materialized.bp, ended.session.materializer)
        }
    }

    /** Called by the debug adapter when execution stops at a binary instruction. */
    fun breakpointHit(position: BinaryExecutionPosition) {
        _executionPosition.value = position
    }

    /** Called when the debugger resumes execution. */
    fun executionResumed() {
        _executionPosition.value = null
    }

    private suspend fun runSession(active: ActiveSession, initialPushDone: CompletableDeferred<Unit>) {
        val session = active.session
        val registry = BinaryBreakpointRegistry.getInstance(project)

        // Rehome pass: path-with-different-identity breakpoints.
        if (session.launchedPath != null) {
            val toRehome = registry.forPathWithDifferentIdentity(session.launchedPath, session.identity)
            for (bp in toRehome) {
                val newAnchor = try {
                    session.rehomer?.rehome(bp.anchor)
                } catch (e: Exception) {
                    // For example a damaged name section, which the runtime ignores.
                    HexanaLog.LOG.warn("BreakpointMaterializationCoordinator: rehoming failed for ${bp.id}", e)
                    null
                }
                if (newAnchor != null) {
                    registry.applyRehome(bp.id, session.identity, newAnchor)
                } else {
                    registry.markStale(bp.id)
                }
            }
        }

        // Collect exact-identity breakpoints (after rehoming may have added some).
        val exactBps = wantedBreakpoints(session, registry.breakpoints.value)
        HexanaLog.LOG.warn(
            "hexana-bp: session ${session.sessionId.take(8)} identity sha=${session.identity.contentSha256.take(12)} " +
                "path=${session.launchedPath}: ${exactBps.size} matching enabled breakpoint(s), " +
                "registry total=${registry.breakpoints.value.size}"
        )

        // A failed breakpoint does not end the pass, so a frozen-target debug process
        // awaiting the initial push never hangs past its timeout needlessly.
        applyChanges(active, exactBps)
        initialPushDone.complete(Unit)

        coroutineScope {
            launch { summarizeAfterDeadline(active, exactBps.map { it.id }) }
            // The flow keeps only the newest list while a change is applied, so the user's last choice wins.
            registry.breakpoints.collect { applyChanges(active, wantedBreakpoints(session, it)) }
        }
    }

    private fun wantedBreakpoints(session: MaterializationSession, all: List<BinaryBreakpoint>): List<BinaryBreakpoint> =
        all.filter { session.identity.matches(it.identity) && it.enabled && !it.stale }

    /** Makes the debugger's breakpoints the [wanted] ones. Suspends until the materializer has handled every change. */
    private suspend fun applyChanges(active: ActiveSession, wanted: List<BinaryBreakpoint>) {
        val wantedIds = wanted.mapTo(HashSet()) { it.id }
        val removed = ArrayList<Materialized>()
        val added = ArrayList<Materialized>()
        synchronized(lock) {
            if (activeSession !== active) return
            active.materialized.values.filterTo(removed) { it.bp.id !in wantedIds }
            removed.forEach { active.materialized -= it.bp.id }
            wanted.filter { it.id !in active.materialized }.mapTo(added, ::Materialized)
            added.forEach { active.materialized[it.bp.id] = it }
            _states.update { states ->
                states - removed.map { it.bp.id }.toSet() +
                    added.associate { it.bp.id to SessionBreakpointState(MaterializationState.PENDING, null) }
            }
        }
        for (materialized in removed) dematerialize(materialized.bp, active.session.materializer)
        for (materialized in added) {
            // Materializers may block without suspending, so check here whether the session is over.
            currentCoroutineContext().ensureActive()
            materializeOne(active, materialized)
        }
    }

    /** Any of [initialIds] that is still PENDING after the deadline becomes FAILED. Then one notification. */
    private suspend fun summarizeAfterDeadline(active: ActiveSession, initialIds: List<String>) {
        delay(active.session.deadlineMs)
        val finalStates = synchronized(lock) {
            if (activeSession !== active) return
            _states.updateAndGet { states ->
                states + states.filter { (id, v) -> id in initialIds && v.state == MaterializationState.PENDING }.mapValues {
                    SessionBreakpointState(MaterializationState.FAILED, "adapter did not resolve the breakpoint")
                }
            }
        }

        // Notify.
        val verified = finalStates.count { it.value.state == MaterializationState.VERIFIED }
        val degraded = finalStates.count { it.value.state == MaterializationState.DEGRADED }
        val failedCount = finalStates.count { it.value.state == MaterializationState.FAILED }
        if (finalStates.isNotEmpty()) {
            val sb = StringBuilder("Binary breakpoints: $verified applied")
            if (degraded > 0) sb.append(", $degraded degraded")
            if (failedCount > 0) sb.append(", $failedCount failed")
            val type = if (failedCount > 0 || degraded > 0) NotificationType.WARNING else NotificationType.INFORMATION
            try {
                Notification(HexanaService.NOTIFICATION_GROUP, sb.toString(), type).notify(project)
            } catch (e: Exception) {
                HexanaLog.LOG.warn("BreakpointMaterializationCoordinator: notification failed", e)
            }
        }
    }

    /**
     * Pushes one breakpoint to the adapter and SUSPENDS until [BreakpointMaterializer.materialize]
     * returns. Must not fire-and-forget: [runSession]'s initial push completes (and frozen-target
     * debug processes issue their first continue) only after every materialize call returned, so
     * an inner launch here would reintroduce the insert-after-continue race.
     */
    private suspend fun materializeOne(active: ActiveSession, materialized: Materialized) {
        val bp = materialized.bp
        try {
            active.session.materializer.materialize(bp) { result ->
                val newState = when (result) {
                    is MaterializationResult.Verified ->
                        SessionBreakpointState(MaterializationState.VERIFIED, null)
                    is MaterializationResult.Degraded ->
                        SessionBreakpointState(MaterializationState.DEGRADED, result.resolvedDescription)
                    is MaterializationResult.Failed ->
                        SessionBreakpointState(MaterializationState.FAILED, result.reason)
                }
                setState(active, materialized, newState)
                HexanaLog.LOG.warn("hexana-bp: materialize ${bp.id.take(8)} -> $result")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setState(
                active, materialized,
                SessionBreakpointState(MaterializationState.FAILED, e.message ?: "exception during materialize"),
            )
            HexanaLog.LOG.warn("BreakpointMaterializationCoordinator: materialize threw for ${bp.id}", e)
        }
    }

    /** Reports can arrive late. One for a removed breakpoint or for another session is ignored. */
    private fun setState(active: ActiveSession, materialized: Materialized, state: SessionBreakpointState) {
        val id = materialized.bp.id
        synchronized(lock) {
            if (activeSession === active && active.materialized[id] === materialized) _states.update { it + (id to state) }
        }
    }

    private suspend fun dematerialize(bp: BinaryBreakpoint, materializer: BreakpointMaterializer) {
        try {
            materializer.dematerialize(bp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HexanaLog.LOG.warn("BreakpointMaterializationCoordinator: dematerialize failed for ${bp.id}", e)
        }
    }

    fun dispose() {
        scope.cancel()
    }
}
