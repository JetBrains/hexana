package org.jetbrains.hexana.breakpoints

import org.jetbrains.hexana.run.AddressBreakpointOutcome
import org.jetbrains.hexana.run.GdbstubBreakpointLedger
import org.jetbrains.hexana.run.LldbCommunicator
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BreakpointMaterializer
import org.jetbrains.hexana.shared.MaterializationResult

/** Base marker bit of LLDB wasm-gdbstub code addresses. */
private const val GDBSTUB_PC_BASE = 0x4000000000000000UL

/**
 * Encodes a wasm byte offset as an LLDB wasm-gdbstub code address:
 * `0x4000000000000000 | (moduleId << 32) | byteOffset`, the inverse of
 * [org.jetbrains.hexana.shared.wasmOffsetForGdbPc] and
 * [org.jetbrains.hexana.shared.wasmModuleIdForGdbPc].
 */
internal fun encodeGdbstubPc(moduleId: Int, byteOffset: Long): ULong =
    GDBSTUB_PC_BASE or (moduleId.toULong() shl 32) or byteOffset.toULong()

/** The address breakpoint commands of [LldbCommunicator], as a seam for tests. */
internal interface GdbstubBreakpointPort {
    val isRunning: Boolean

    /** See [LldbCommunicator.sendAddressBreakpointChecked]. */
    fun set(
        address: ULong,
        onlyWhenStopped: Boolean,
        timeoutMs: Long,
        onAnswer: (AddressBreakpointOutcome) -> Unit,
    ): AddressBreakpointOutcome

    /** See [LldbCommunicator.removeBreakpointById]. */
    fun delete(id: Int, onlyWhenStopped: Boolean): Boolean
}

private class LldbBreakpointPort(private val communicator: LldbCommunicator) : GdbstubBreakpointPort {
    override val isRunning: Boolean get() = communicator.isRunning

    override fun set(
        address: ULong,
        onlyWhenStopped: Boolean,
        timeoutMs: Long,
        onAnswer: (AddressBreakpointOutcome) -> Unit,
    ): AddressBreakpointOutcome = communicator.sendAddressBreakpointChecked(address, onlyWhenStopped, timeoutMs, onAnswer)

    override fun delete(id: Int, onlyWhenStopped: Boolean): Boolean = communicator.removeBreakpointById(id, onlyWhenStopped)
}

/**
 * Materializes [BinaryAnchor.Wasm] breakpoints on a wasm gdbstub session
 * (WAMR and wasmtime `-g`): the anchor's byte offset is encoded as a stub
 * PC and set as an LLDB address breakpoint.
 *
 * The primary constructor takes a [GdbstubBreakpointPort] so tests need no
 * [LldbCommunicator]; the secondary constructor binds a real communicator.
 *
 * With `changeOnlyWhenStopped`, a change made while the program runs waits for
 * [applyParkedChanges]. The ledger gets every LLDB id, also from an answer that
 * comes after the reply limit; such an answer is reported when it arrives.
 *
 * `onAdditionParked` is called without a lock when a new breakpoint has to wait for the next stop.
 */
class GdbstubWasmMaterializer internal constructor(
    override val runtimeName: String,
    private val port: GdbstubBreakpointPort,
    private val ledger: GdbstubBreakpointLedger,
    private val changeOnlyWhenStopped: Boolean,
    private val replyTimeoutMs: () -> Long,
    private val moduleIdProvider: () -> Int,
    private val onAdditionParked: () -> Unit,
) : BreakpointMaterializer {

    internal constructor(
        runtimeName: String,
        port: GdbstubBreakpointPort,
        ledger: GdbstubBreakpointLedger,
        changeOnlyWhenStopped: Boolean,
        replyTimeoutMs: () -> Long,
        moduleIdProvider: () -> Int,
    ) : this(runtimeName, port, ledger, changeOnlyWhenStopped, replyTimeoutMs, moduleIdProvider, onAdditionParked = {})

    constructor(
        runtimeName: String,
        communicator: LldbCommunicator,
        ledger: GdbstubBreakpointLedger = GdbstubBreakpointLedger(),
        changeOnlyWhenStopped: Boolean = false,
        replyTimeoutMs: () -> Long = { 5_000 },
        moduleIdProvider: () -> Int = { 0 },
        onAdditionParked: () -> Unit = {},
    ) : this(
        runtimeName,
        LldbBreakpointPort(communicator),
        ledger,
        changeOnlyWhenStopped,
        replyTimeoutMs,
        moduleIdProvider,
        onAdditionParked,
    )

    /** One breakpoint of the IDE in this session. The variables are guarded by [lock]. */
    private class Addition(val address: ULong, val report: (MaterializationResult) -> Unit) {
        var lldbId: Int? = null
        var isAnswered = false
        var isRemoved = false
    }

    /** Never held while a command is sent. LLDB's output thread takes it too. */
    private val lock = Any()

    /** By [BinaryBreakpoint.id], until the breakpoint is removed. */
    private val additions = HashMap<String, Addition>()
    private val parkedAdditions = LinkedHashSet<Addition>()

    /** LLDB breakpoints without a location when LLDB answered. */
    private val pendingLldbIds = HashSet<Int>()

    override suspend fun materialize(bp: BinaryBreakpoint, report: (MaterializationResult) -> Unit) {
        val anchor = bp.anchor
        if (anchor !is BinaryAnchor.Wasm) {
            report(MaterializationResult.Failed("native anchor not supported by the wasm gdbstub adapter"))
            return
        }
        val addition = Addition(encodeGdbstubPc(moduleIdProvider(), anchor.byteOffset), report)
        synchronized(lock) {
            additions[bp.id] = addition
            val takenOver = ledger.takeOverParkedDeletion(addition.address)
            if (takenOver != null) {
                addition.lldbId = takenOver
                report(liveResult(isResolved = takenOver !in pendingLldbIds))
                return
            }
        }
        send(addition)
    }

    override suspend fun dematerialize(bp: BinaryBreakpoint) {
        // Deleting by LLDB's id is precise. `breakpoint delete -f` would also
        // wipe the user's file/line breakpoints. If the id is not known yet,
        // the late answer parks the deletion.
        val id = synchronized(lock) {
            val addition = additions.remove(bp.id) ?: return
            addition.isRemoved = true
            parkedAdditions -= addition
            addition.lldbId?.also(ledger::markRemoved)
        } ?: return
        if (port.delete(id, changeOnlyWhenStopped)) return
        ledger.parkDeletion(id)
        applyParkedChangesIfStopped()
    }

    /**
     * Applies the changes that waited for a stop: first the ledger's deletions, then the parked additions. A change that
     * cannot be sent, because the program runs again, stays parked. Waits for LLDB's answers.
     */
    fun applyParkedChanges() {
        applyParkedDeletions()
        val attempted = HashSet<Addition>()
        while (true) {
            // Each addition is taken out under the lock, so two callers never send the same one.
            val addition = synchronized(lock) {
                parkedAdditions.firstOrNull { it !in attempted }?.also { parkedAdditions -= it }
            } ?: return
            attempted += addition
            send(addition)
        }
    }

    private fun applyParkedDeletions() = ledger.applyParkedDeletions { port.delete(it, changeOnlyWhenStopped) }

    /** After parking a change: the program may have stopped in between, and nobody else would apply it at that stop. */
    private fun applyParkedChangesIfStopped() {
        if (!port.isRunning) applyParkedChanges()
    }

    private fun send(addition: Addition) {
        val outcome = port.set(addition.address, changeOnlyWhenStopped, replyTimeoutMs()) { recordAnswer(addition, it) }
        if (outcome.notSent) {
            synchronized(lock) {
                if (addition.isRemoved) return
                parkedAdditions += addition
                addition.report(MaterializationResult.Degraded(runtimeName, "will be set when the program stops next"))
            }
            applyParkedChangesIfStopped()
            if (synchronized(lock) { addition in parkedAdditions }) onAdditionParked()
            return
        }
        val needsDeletion = synchronized(lock) {
            // The answer may have arrived right after the wait ended. It has reported the result then.
            if (!addition.isAnswered && !addition.isRemoved) {
                addition.report(MaterializationResult.Failed(outcome.error ?: "LLDB did not answer in time"))
            }
            addition.isAnswered && (outcome.error != null || addition.isRemoved)
        }
        if (needsDeletion) applyParkedDeletions()
    }

    /** Runs on LLDB's output thread, in time or late, so it sends no command: a deletion is only parked here. */
    private fun recordAnswer(addition: Addition, outcome: AddressBreakpointOutcome) {
        synchronized(lock) {
            addition.isAnswered = true
            val id = outcome.breakpointId
            if (id != null && outcome.error == null) {
                addition.lldbId = id
                if (!outcome.resolved) pendingLldbIds += id
                ledger.addAddressBreakpoint(id, addition.address)
            }
            // Without an address in the ledger, nobody can take over a breakpoint that LLDB could not set.
            if (id != null && (outcome.error != null || addition.isRemoved)) ledger.parkDeletion(id)
            if (addition.isRemoved) return
            addition.report(outcome.error?.let(MaterializationResult::Failed) ?: liveResult(outcome.resolved))
        }
    }

    private fun liveResult(isResolved: Boolean): MaterializationResult =
        if (isResolved) MaterializationResult.Verified
        else MaterializationResult.Degraded(runtimeName, "address breakpoint pending in $runtimeName")
}
