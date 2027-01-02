package org.jetbrains.hexana.breakpoints

import com.intellij.configurationStore.BatchUpdateListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointListener
import com.intellij.xdebugger.breakpoints.XBreakpointManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.jetbrains.hexana.HexanaLog
import org.jetbrains.hexana.shared.BinaryBreakpoint
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure sync-logic for mirroring [BinaryBreakpoint] registry entries to/from
 * [XBreakpointManager] [XBreakpoint]s.
 *
 * Extracted from [XBreakpointMirror] so it can be tested without the platform.
 *
 * [onCreate] is called when a registry entry needs an XBreakpoint created.
 * [onRemove] is called when an XBreakpoint should be removed.
 * [onSetEnabled] is called when the registry should take over the enabled state of an XBreakpoint.
 * [onMirrorEnabled] is called when an existing XBreakpoint should take over the enabled state of the registry.
 * [onSyncNeeded] is called after a user's change of an XBreakpoint. It must lead to an [onRegistryUpdate] with the registry's
 * value of that later time, even if the value is the same as before.
 *
 * Platform events can come on any thread. No lock is held while a callback runs. All calls of [onRegistryUpdate] are on one
 * thread.
 */
class MirrorSyncLogic(
    private val onCreate: (registryId: String) -> Unit,
    private val onRemove: (registryId: String) -> Unit,
    private val onSetEnabled: (registryId: String, enabled: Boolean) -> Unit,
    private val onMirrorEnabled: (registryId: String, enabled: Boolean) -> Unit = { _, _ -> },
    private val onSyncNeeded: () -> Unit = {},
) {
    /** Only events on this thread are echoes of the sync. An event on another thread is a user's change. */
    @Volatile
    private var syncingThread: Thread? = null

    /** The thread of the last sync, also after it has ended. */
    @Volatile
    private var syncThread: Thread? = null

    /** The mirrored ids with their last known enabled state, null if it is not known. Guarded by itself. */
    private val mirrored = mutableMapOf<String, Boolean?>()

    /**
     * Ids that changed on another thread than that of the sync. The sync or a user may have set the XBreakpoint to another
     * value meanwhile, so the next sync sends the state of the registry in any case. Guarded by [mirrored].
     */
    private val changedElsewhere = mutableSetOf<String>()

    /**
     * Called when the registry flow emits a new breakpoints list.
     *
     * Creates XBreakpoints for new registry entries, removes mirrors for
     * entries that no longer exist in the registry, and passes on enabled
     * states that differ from the last known ones.
     */
    fun onRegistryUpdate(bps: List<BinaryBreakpoint>) {
        val currentIds = bps.map { it.id }.toSet()
        val toCreate: List<BinaryBreakpoint>
        val toRemove: List<String>
        val toUpdate: List<BinaryBreakpoint>
        syncThread = Thread.currentThread()
        synchronized(mirrored) {
            toCreate = bps.filter { it.id !in mirrored }
            toRemove = mirrored.keys.filter { it !in currentIds }
            toUpdate = bps.filter { it.id in mirrored && (mirrored[it.id] != it.enabled || it.id in changedElsewhere) }
            bps.forEach { mirrored[it.id] = it.enabled }
            toRemove.forEach { mirrored.remove(it) }
            changedElsewhere.clear()
        }
        syncingThread = Thread.currentThread()
        try {
            toCreate.forEach { onCreate(it.id) }
            toRemove.forEach { onRemove(it) }
            toUpdate.forEach { onMirrorEnabled(it.id, it.enabled) }
        } finally {
            syncingThread = null
        }
    }

    /**
     * Called when the platform fires [XBreakpointListener.breakpointChanged].
     *
     * Only propagates to the registry if it is not an echo of [onRegistryUpdate]
     * (avoiding feedback loops). The registry changes first: a sync that runs in
     * between would otherwise write the old value back.
     *
     * If two threads change the same breakpoint at once, the registry decides which
     * change wins, and the sync asked for here gives its state to the XBreakpoint.
     */
    fun onXbpEnabledChanged(registryId: String, enabled: Boolean) {
        if (syncingThread === Thread.currentThread()) return
        onSetEnabled(registryId, enabled)
        synchronized(mirrored) {
            if (registryId in mirrored) {
                mirrored[registryId] = enabled
                if (syncThread !== Thread.currentThread()) changedElsewhere += registryId
            }
        }
        onSyncNeeded()
    }

    /**
     * Called when the platform fires [XBreakpointListener.breakpointRemoved].
     *
     * Only propagates if it is not an echo of [onRegistryUpdate].
     */
    fun onXbpRemoved(registryId: String) {
        if (syncingThread === Thread.currentThread()) return
        synchronized(mirrored) { mirrored.remove(registryId) }
        onRemove(registryId)
    }

    /** Whether the given registry id is currently tracked as mirrored. */
    fun isMirrored(registryId: String): Boolean = synchronized(mirrored) { registryId in mirrored }

    /** Marks [ids] as mirrored with an unknown enabled state, so the next update passes on the state of the registry. */
    fun seedMirrored(ids: Collection<String>) {
        synchronized(mirrored) { ids.forEach { mirrored[it] = null } }
    }

    /** Like [seedMirrored], but forgets all other ids, so the next update creates those that the registry still has. */
    fun restart(ids: Collection<String>) {
        synchronized(mirrored) {
            mirrored.clear()
            changedElsewhere.clear()
            ids.forEach { mirrored[it] = null }
        }
    }
}

/**
 * Makes the enabled state equal in both stores when the project is opened or `workspace.xml` is loaded again. The registry
 * wins: its file can have changed while the project was closed, and the platform writes the XBreakpoints to disk less often
 * than the registry.
 *
 * The exception is a disabled XBreakpoint without [HexanaBinaryBreakpointProperties.enabledInSync] whose entry is not stale.
 * An older version wrote it, and only the user can have disabled it. There is no exception with [registryWins], which is for
 * the XBreakpoints of a saved context: that can be much older than the registry.
 */
internal fun reconcileEnabled(
    registry: BinaryBreakpointRegistry,
    xbps: Collection<XBreakpoint<HexanaBinaryBreakpointProperties>>,
    registryWins: Boolean = false,
) {
    val entries = registry.breakpoints.value.associateBy { it.id }
    for (xbp in xbps) {
        val properties = xbp.properties ?: continue
        val entry = entries[properties.registryId] ?: continue
        when {
            entry.enabled == xbp.isEnabled -> Unit
            !registryWins && !xbp.isEnabled && !properties.enabledInSync && !entry.stale -> registry.setEnabled(entry.id, false)
            else -> xbp.isEnabled = entry.enabled
        }
        properties.enabledInSync = true
    }
}

/** The [xbps] without a registry entry, also those without an id, which older versions left behind on every restart. */
internal fun findOrphans(
    registry: BinaryBreakpointRegistry,
    xbps: Collection<XBreakpoint<HexanaBinaryBreakpointProperties>>,
): List<XBreakpoint<HexanaBinaryBreakpointProperties>> {
    val knownIds = registry.breakpoints.value.map { it.id }.toSet()
    return xbps.filter { it.properties?.registryId !in knownIds }
}

/**
 * Project service that keeps the [BinaryBreakpointRegistry] and the platform
 * [XBreakpointManager] in sync.
 *
 * Registry flow changes drive the creation, removal and enabled state of
 * XBreakpoints. Platform-side changes (user toggles enable/disable or removes a
 * breakpoint in the dialog) propagate back to the registry, except for the
 * echoes that [MirrorSyncLogic] ignores, preventing oscillation.
 *
 * The platform calls the listener on the thread that made the change, and for a
 * removal under the lock of its breakpoint manager. The listener therefore takes
 * no read or write action and never waits for the EDT.
 *
 * When `workspace.xml` changes on disk, the platform removes all XBreakpoints and
 * adds those of the file, within a batch update. A removal during a batch is
 * therefore not taken for a user's, and after the batch the registry restores what
 * is missing.
 *
 * On a branch or task switch the platform replaces its breakpoints by those of a saved context, without a batch update.
 * [beforeContextChange] takes Hexana's XBreakpoints out before that. Only this removal is within a batch of its own, which
 * ends before the platform clears or loads. That works because no binary breakpoints are left by then. Afterwards the
 * registry restores them and wins also on their enabled state. So the breakpoints are the same on every branch.
 *
 * Must be started eagerly; register as a [com.intellij.openapi.startup.ProjectActivity]
 * or via the `<projectService>` eager-init mechanism.
 */
@Service(Service.Level.PROJECT)
final class XBreakpointMirror(private val project: Project) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registry = BinaryBreakpointRegistry.getInstance(project)
    private val type = com.intellij.xdebugger.breakpoints.XBreakpointType
        .EXTENSION_POINT_NAME.extensionList
        .filterIsInstance<HexanaBinaryBreakpointType>()
        .firstOrNull()

    private val logic = MirrorSyncLogic(
        onCreate = { id -> createXbp(id) },
        onRemove = { id -> removeXbp(id) },
        onSetEnabled = { id, enabled -> registry.setEnabled(id, enabled) },
        onMirrorEnabled = { id, enabled -> findXbp(id)?.isEnabled = enabled },
        // The registry flow drops equal values, so a quick change there and back would start no sync.
        onSyncNeeded = { syncLater() },
    )

    /** Above 0 while the platform loads changed settings files again, and while [beforeContextChange] removes XBreakpoints. */
    private val batchDepth = AtomicInteger()

    /** Set from a context change until the restore that follows it. Only the EDT uses it. */
    private var isContextChanged = false

    companion object {
        fun getInstance(project: Project): XBreakpointMirror = project.service()
    }

    init {
        if (type == null) {
            HexanaLog.LOG.warn("XBreakpointMirror: HexanaBinaryBreakpointType not found; mirroring disabled")
        } else {
            // Observe platform breakpoint changes.
            val connection = project.messageBus.connect()
            connection.subscribe(
                XBreakpointListener.TOPIC,
                object : XBreakpointListener<XBreakpoint<*>> {
                    override fun breakpointChanged(xbp: XBreakpoint<*>) {
                        val props = (xbp.properties as? HexanaBinaryBreakpointProperties) ?: return
                        val id = props.registryId.takeIf { it.isNotBlank() } ?: return
                        logic.onXbpEnabledChanged(id, xbp.isEnabled)
                    }

                    override fun breakpointRemoved(xbp: XBreakpoint<*>) {
                        if (batchDepth.get() > 0) return
                        val props = (xbp.properties as? HexanaBinaryBreakpointProperties) ?: return
                        val id = props.registryId.takeIf { it.isNotBlank() } ?: return
                        // The registry first: a sync that runs in between would otherwise create the breakpoint again.
                        registry.remove(id)
                        logic.onXbpRemoved(id)
                    }
                },
            )

            connection.subscribe(
                BatchUpdateListener.TOPIC,
                object : BatchUpdateListener {
                    override fun onBatchUpdateStarted() {
                        batchDepth.incrementAndGet()
                    }

                    override fun onBatchUpdateFinished() {
                        // The mirror can be created within a batch, and then sees only its end.
                        if (batchDepth.updateAndGet { maxOf(it - 1, 0) } == 0) restoreLater()
                    }
                },
            )

            adoptXBreakpoints()

            // Observe registry and sync to platform.
            registry.breakpoints
                .onEach { syncLater() }
                .launchIn(scope)
        }
    }

    /** Takes over the XBreakpoints that the platform has loaded, from its file or from a saved context. */
    private fun adoptXBreakpoints(registryWins: Boolean = false) {
        val t = type ?: return
        val xbpManager = XDebuggerManager.getInstance(project).breakpointManager
        val xbps = xbpManager.getBreakpoints(t)
        logic.restart(xbps.mapNotNull { xbp -> xbp.properties?.registryId?.takeIf { it.isNotBlank() } })
        reconcileEnabled(registry, xbps, registryWins)
        for (xbp in findOrphans(registry, xbps)) {
            ApplicationManager.getApplication().invokeLater(
                {
                    // A reload since then can have replaced the XBreakpoint or brought its entry back.
                    if (xbp !in findOrphans(registry, xbpManager.getBreakpoints(t))) return@invokeLater
                    com.intellij.openapi.application.runWriteAction {
                        xbpManager.removeBreakpoint(xbp)
                    }
                },
                project.disposed,
            )
        }
    }

    /**
     * Call before the platform replaces its breakpoints by those of a saved context, for example on a branch switch. It sends
     * the same events for that as for a removal by the user. So the XBreakpoints leave here, without their entries, and the
     * registry restores them afterwards. Call on the EDT.
     */
    fun beforeContextChange() {
        val t = type ?: return
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        isContextChanged = true
        batchDepth.incrementAndGet()
        try {
            manager.getBreakpoints(t).toList().forEach(manager::removeBreakpoint)
        } finally {
            if (batchDepth.decrementAndGet() == 0) restoreLater()
        }
    }

    /** A batch can end on any thread, so the work is queued for the EDT, where it cannot overlap with a sync. */
    private fun restoreLater() {
        ApplicationManager.getApplication().invokeLater(
            {
                // The end of a newer batch queues this again.
                if (batchDepth.get() == 0) {
                    adoptXBreakpoints(registryWins = isContextChanged)
                    isContextChanged = false
                    logic.onRegistryUpdate(registry.breakpoints.value)
                }
            },
            ModalityState.nonModal(),
            project.disposed,
        )
    }

    /** The sync reads the value of the registry when it runs, because an earlier one can be older than a change made since. */
    private fun syncLater() {
        ApplicationManager.getApplication().invokeLater({ logic.onRegistryUpdate(registry.breakpoints.value) }, project.disposed)
    }

    /**
     * Enables or disables the breakpoint in the registry and in the Breakpoints dialog, within this call. An unknown id
     * does nothing. Call on the EDT.
     */
    fun setEnabled(registryId: String, enabled: Boolean) {
        findXbp(registryId)?.isEnabled = enabled
        // The listener has already done this if the XBreakpoint changed. It has not if there is no XBreakpoint yet, or
        // if the XBreakpoint had this value because an earlier change of the registry has not reached it.
        registry.setEnabled(registryId, enabled)
    }

    /**
     * Removes the breakpoint from the registry and from the Breakpoints dialog, within this call. An unknown id does
     * nothing. Call on the EDT.
     */
    fun remove(registryId: String) {
        findXbp(registryId)?.let { xbp ->
            com.intellij.openapi.application.runWriteAction {
                XDebuggerManager.getInstance(project).breakpointManager.removeBreakpoint(xbp)
            }
        }
        registry.remove(registryId)
    }

    private fun findXbp(registryId: String): XBreakpoint<HexanaBinaryBreakpointProperties>? {
        val t = type ?: return null
        return XDebuggerManager.getInstance(project).breakpointManager.getBreakpoints(t)
            .firstOrNull { it.properties?.registryId == registryId }
    }

    private fun createXbp(registryId: String) {
        val t = type ?: return
        ApplicationManager.getApplication().invokeLater(
            {
                // The entry can be gone or changed since the sync that asked for the XBreakpoint.
                val entry = registry.breakpoints.value.firstOrNull { it.id == registryId } ?: return@invokeLater
                com.intellij.openapi.application.runWriteAction {
                    try {
                        // A reload since then can have brought the XBreakpoint back.
                        if (findXbp(registryId) != null) return@runWriteAction
                        val xbpManager = XDebuggerManager.getInstance(project).breakpointManager
                        val props = HexanaBinaryBreakpointProperties().also {
                            it.registryId = registryId
                            it.enabledInSync = true
                        }
                        xbpManager.addBreakpoint(t, props).isEnabled = entry.enabled
                        logic.seedMirrored(listOf(registryId))
                    } catch (e: Exception) {
                        HexanaLog.LOG.warn("XBreakpointMirror: failed to create XBreakpoint for $registryId", e)
                    }
                }
            },
            project.disposed,
        )
    }

    private fun removeXbp(registryId: String) {
        ApplicationManager.getApplication().invokeLater(
            {
                com.intellij.openapi.application.runWriteAction {
                    try {
                        // A reload since then can have brought the entry back.
                        if (registry.breakpoints.value.any { it.id == registryId }) return@runWriteAction
                        val xbp = findXbp(registryId) ?: return@runWriteAction
                        XDebuggerManager.getInstance(project).breakpointManager.removeBreakpoint(xbp)
                    } catch (e: Exception) {
                        HexanaLog.LOG.warn("XBreakpointMirror: failed to remove XBreakpoint for $registryId", e)
                    }
                }
            },
            project.disposed,
        )
    }

    fun dispose() {
        scope.cancel()
    }
}
