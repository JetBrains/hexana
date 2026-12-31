package org.jetbrains.hexana.run

import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.hexana.breakpoints.encodeGdbstubPc
import org.jetbrains.hexana.shared.WasmLineLookup
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What became of a line breakpoint for which LLDB found no code at first. */
sealed interface LineBreakpointResult {
    data object Set : LineBreakpointResult

    /** The module gives no address for the line. */
    data class NotSet(val reason: WasmLineLookup.Reason) : LineBreakpointResult

    /** LLDB did not accept an address of the line. [text] is what it said, empty if it gave no reason. */
    data class Rejected(val text: String) : LineBreakpointResult
}

/**
 * The line breakpoints of one debug-server session and their LLDB ids. [B] is the IDE's breakpoint.
 *
 * With [changeOnlyWhenStopped], a deletion waits in the [ledger] while the program runs, and [send] sends nothing.
 *
 * A breakpoint for which LLDB finds no code is *pending*. [findPending] looks its line up with [findOffsets], which gets the
 * file path and the line and returns null if it was cancelled. [resolvePending] then sets address breakpoints there.
 * [onLatePending] is called when a breakpoint turns out to be pending after [send] has returned. [onRemovedAnswered] is called
 * when LLDB gives the id of a breakpoint that was removed meanwhile, which [deleteRemoved] then has to delete. Both can run on
 * LLDB's output thread, so they must hand the work to another one.
 */
class GdbstubLineBreakpoints<B : Any>(
    private val ledger: GdbstubBreakpointLedger,
    private val communicator: LldbCommunicator,
    private val changeOnlyWhenStopped: Boolean,
    private val findOffsets: ((String, Int) -> WasmLineLookup?)? = null,
    private val onLatePending: () -> Unit = {},
    private val onRemovedAnswered: () -> Unit = {},
) {
    /** The user's breakpoint at the first stop after connecting. */
    sealed interface FirstStop<out B> {
        data class Line<B>(val breakpoint: B) : FirstStop<B>
        data object Address : FirstStop<Nothing>
        data object None : FirstStop<Nothing>
    }

    /** A file path and a line, 1-based. Guarded by [sentBreakpoints]. */
    private class Sent(val location: Pair<String, Int>) {
        /** LLDB's breakpoint for the file and the line. Null before its answer, and once address breakpoints replace it. */
        var id: Int? = null
        var isRemoved = false

        /** LLDB has the breakpoint, but found no code for it, and no address breakpoint replaces it yet. */
        var isPending = false

        /** [send] has returned without an answer. */
        var isAnswerLate = false

        var lookup: WasmLineLookup? = null

        /** The offsets of [lookup] that were asked for, with LLDB's answer or null while it is missing. */
        val outcomes = LinkedHashMap<Int, AddressBreakpointOutcome?>()

        /** [resolvePending] is still asking for the offsets, and decides afterwards. */
        var isAsking = false

        /** The result for [lookup] was reported. It is not tried again. */
        var isDecided = false

        /** The program stops at the breakpoint. */
        var isConfirmed = false

        /** No address breakpoint is wanted any more: one that still arrives is deleted. */
        val isObsolete: Boolean get() = isRemoved || !isPending

        val addressIds: List<Int> get() = outcomes.values.mapNotNull { it?.breakpointId }
        val ids: List<Int> get() = listOfNotNull(id) + addressIds
    }

    /** What was sent and not removed. Guarded by itself; never locked while a command is sent. */
    private val sentBreakpoints = HashMap<B, Sent>()

    /** The last removed state of each breakpoint, for [takeBack]. Guarded by [sentBreakpoints]. */
    private val removedBreakpoints = HashMap<B, Sent>()

    /** Guards [isResolving] and [isResolvingAgain]. */
    private val turn = ReentrantLock()
    private val turnEnded = turn.newCondition()
    private var isResolving = false
    private var isResolvingAgain = false

    /** The last callback of [resolvePending], for an answer that comes after it has returned. */
    @Volatile
    private var onResult: (B, Pair<String, Int>, LineBreakpointResult) -> Unit = { _, _, _ -> }

    /**
     * Sends the breakpoints of [registered] that LLDB does not have yet, each at its present file path and line, and waits
     * for the answers. [registered] may change meanwhile: a breakpoint that is moved or removed while it is sent follows.
     */
    fun sendNew(
        registered: Map<B, Pair<String, Int>>,
        timeLeftMs: () -> Long,
        onAnswer: (B, Pair<String, Int>, AddressBreakpointOutcome) -> Unit,
    ) {
        for (breakpoint in registered.keys) {
            // Not the entry of the iteration: it keeps the old location if the breakpoint was moved during an earlier wait.
            var next = registered[breakpoint]
            while (next != null) {
                val location = next
                send(breakpoint, location.first, location.second, timeLeftMs()) { onAnswer(breakpoint, location, it) }
                next = registered[breakpoint]
                if (next == location) break
                remove(breakpoint, onlyAt = location)
            }
        }
    }

    /**
     * Sends `breakpoint set --file "<name of the file>" --line <line>` and records its id when LLDB answers, in time or late.
     * Does nothing if [breakpoint] was sent before and not removed. If it was removed from the same line and LLDB still has
     * it, it only cancels the deletion, and [onAnswer] gets a set breakpoint as set again.
     *
     * [onAnswer] gets LLDB's answer under the rules of [LldbCommunicator.ask], unless [breakpoint] was removed meanwhile.
     *
     * @return the answer, or `null` if none came within [timeoutMs] or nothing was sent.
     */
    fun send(
        breakpoint: B,
        filePath: String,
        line: Int,
        timeoutMs: Long,
        onAnswer: (AddressBreakpointOutcome) -> Unit = {},
    ): LldbAnswer? {
        val baseName = filePath.substringAfterLast('/').substringAfterLast('\\')
        val sent = Sent(filePath to line)
        val takenBack = synchronized(sentBreakpoints) {
            if (breakpoint in sentBreakpoints) return null
            takeBack(breakpoint, sent.location).also { sentBreakpoints[breakpoint] = it ?: sent }
        }
        if (takenBack != null) {
            // A pending one is reported by [resolvePending].
            if (takenBack.isConfirmed) onAnswer(AddressBreakpointOutcome(takenBack.ids.first(), resolved = true, error = null))
            return null
        }
        var isWritten = true
        val answer = communicator.ask(
            LldbQuestion.setBreakpoint("breakpoint set --file \"$baseName\" --line $line"),
            timeoutMs,
            onlyWhenStopped = changeOnlyWhenStopped,
            onNotSent = {
                isWritten = false
                synchronized(sentBreakpoints) { sentBreakpoints.remove(breakpoint, sent) }
            },
        ) { answer ->
            var isLatePending = false
            val isRemoved = synchronized(sentBreakpoints) {
                answer.breakpointId?.let { id ->
                    sent.id = id
                    ledger.addLineBreakpoint(id)
                    if (sent.isRemoved) ledger.parkDeletion(id)
                    sent.isPending = answer.error == null && answer.locations == 0
                    sent.isConfirmed = lineBreakpointOutcome(answer).resolved
                    isLatePending = sent.isPending && sent.isAnswerLate && !sent.isRemoved
                }
                sent.isRemoved
            }
            if (!isRemoved) onAnswer(lineBreakpointOutcome(answer))
            if (isRemoved && answer.breakpointId != null) onRemovedAnswered()
            if (isLatePending) onLatePending()
        }
        // The program may have stopped in between, and whoever handled that stop found the breakpoint reserved here.
        if (!isWritten && !communicator.isRunning) return send(breakpoint, filePath, line, timeoutMs, onAnswer)
        if (isWritten && answer == null) {
            // The answer may have come between the end of the wait and this line.
            val isLatePending = synchronized(sentBreakpoints) {
                sent.isAnswerLate = true
                sent.isPending && !sent.isRemoved
            }
            if (isLatePending) onLatePending()
        }
        return answer
    }

    /**
     * The state of [breakpoint] from before its removal, if it was at [location] and all its deletions still wait for the next
     * stop. The IDE removes and adds a breakpoint again when it changes, and that must not wait for a stop. Call it with
     * [sentBreakpoints] locked.
     */
    private fun takeBack(breakpoint: B, location: Pair<String, Int>): Sent? {
        val sent = removedAt(breakpoint, location) ?: return null
        if (!ledger.takeOverParkedDeletions(sent.ids)) return null
        removedBreakpoints.remove(breakpoint)
        sent.isRemoved = false
        sent.isDecided = false
        return sent
    }

    /** The removed state of [breakpoint] if it was at [location] and LLDB has answered everything about it. */
    private fun removedAt(breakpoint: B, location: Pair<String, Int>): Sent? = removedBreakpoints[breakpoint]?.takeIf {
        it.location == location && (it.isConfirmed || it.isPending) && !it.isAsking && null !in it.outcomes.values
    }

    /** `true` if [breakpoint] was sent to LLDB, answered or not. */
    fun isSent(breakpoint: B): Boolean = synchronized(sentBreakpoints) { breakpoint in sentBreakpoints }

    /**
     * `true` if [send] has to send [breakpoint] at [location] as a new one. `false` for one that the IDE has just removed and
     * added again, also before [send] was called for it.
     */
    fun isNew(breakpoint: B, location: Pair<String, Int>): Boolean = synchronized(sentBreakpoints) {
        !isSent(breakpoint) && removedAt(breakpoint, location)?.let { ledger.areDeletionsParked(it.ids) } != true
    }

    /** `true` if LLDB found no code for its breakpoint [id] so far. */
    fun isPending(id: Int): Boolean = synchronized(sentBreakpoints) { sentBreakpoints.values.any { it.id == id && it.isPending } }

    /**
     * Looks up the line of each pending breakpoint and keeps the result. Asks LLDB nothing and holds no lock while it
     * searches. A breakpoint that was looked up before is not looked up again.
     */
    fun findPending() {
        val findOffsets = findOffsets ?: return
        for ((_, sent) in pending { it.lookup == null }) {
            // Another caller may have done it meanwhile.
            if (synchronized(sentBreakpoints) { sent.isObsolete || sent.lookup != null }) continue
            val lookup = findOffsets(sent.location.first, sent.location.second) ?: continue
            synchronized(sentBreakpoints) { if (!sent.isObsolete && sent.lookup == null) sent.lookup = lookup }
        }
    }

    /**
     * Sets address breakpoints for the pending breakpoints that [findPending] found code for, in all functions of the line or
     * in none. A location that LLDB has found itself in the meantime wins.
     *
     * [onResult] gets each result once. It is called without a lock, never on LLDB's output thread, and possibly after this
     * call: an answer that is not there after [timeLeftMs] is waited for in the background. While the program runs under
     * [changeOnlyWhenStopped], nothing is sent, and the next call tries again.
     *
     * Only one thread does the work. Another caller waits for it, at most [timeLeftMs], and its breakpoints are included.
     */
    fun resolvePending(timeLeftMs: () -> Long, onResult: (B, Pair<String, Int>, LineBreakpointResult) -> Unit) {
        this.onResult = onResult
        turn.withLock {
            if (isResolving) {
                isResolvingAgain = true
                while (isResolving) {
                    val leftMs = timeLeftMs()
                    if (leftMs <= 0) break
                    turnEnded.await(leftMs, TimeUnit.MILLISECONDS)
                }
                return
            }
            isResolving = true
            isResolvingAgain = false
        }
        var isDone = false
        try {
            while (!isDone) {
                resolveOnce(timeLeftMs)
                turn.withLock {
                    isDone = !isResolvingAgain
                    isResolvingAgain = false
                    if (isDone) endTurn()
                }
            }
        } finally {
            if (!isDone) turn.withLock { endTurn() }
        }
    }

    /** Call it with [turn] locked. */
    private fun endTurn() {
        isResolving = false
        turnEnded.signalAll()
    }

    private fun pending(isWanted: (Sent) -> Boolean): List<Pair<B, Sent>> = synchronized(sentBreakpoints) {
        sentBreakpoints.entries.filter { it.value.isPending && isWanted(it.value) }.map { it.key to it.value }
    }

    private fun resolveOnce(timeLeftMs: () -> Long) {
        val pending = pending { it.lookup != null }
        if (pending.isEmpty()) return
        val resolvedIds = communicator.ask(LldbQuestion.resolvedBreakpoints, timeLeftMs(), onlyWhenStopped = changeOnlyWhenStopped)
            ?.matchingBreakpointIds.orEmpty()
        for ((breakpoint, sent) in pending) {
            if (synchronized(sentBreakpoints) { sent.id } in resolvedIds) {
                useLocationOfLldb(breakpoint, sent)
                continue
            }
            when (val lookup = synchronized(sentBreakpoints) { sent.lookup }) {
                is WasmLineLookup.Found -> {
                    askForAddresses(sent, breakpoint, lookup.offsets, timeLeftMs)
                    decide(breakpoint, sent)
                }
                is WasmLineLookup.NotFound -> {
                    val isNew = synchronized(sentBreakpoints) { (!sent.isObsolete && !sent.isDecided).also { sent.isDecided = true } }
                    if (isNew) onResult(breakpoint, sent.location, LineBreakpointResult.NotSet(lookup.reason))
                }
                null -> {}
            }
        }
    }

    /** LLDB has found code for the line after all, so address breakpoints are not needed. */
    private fun useLocationOfLldb(breakpoint: B, sent: Sent) {
        val addressIds = synchronized(sentBreakpoints) {
            if (sent.isObsolete) return
            sent.isPending = false
            sent.isConfirmed = true
            sent.addressIds.onEach(ledger::markRemoved).also { sent.outcomes.clear() }
        }
        deleteOrPark(addressIds)
        onResult(breakpoint, sent.location, LineBreakpointResult.Set)
    }

    private fun askForAddresses(sent: Sent, breakpoint: B, offsets: List<Int>, timeLeftMs: () -> Long) {
        synchronized(sentBreakpoints) { sent.isAsking = true }
        try {
            for (offset in offsets) if (!askForAddress(sent, breakpoint, offset, timeLeftMs)) return
        } finally {
            synchronized(sentBreakpoints) { sent.isAsking = false }
        }
    }

    /** Returns `false` if nothing more can be asked for [sent] now. */
    private fun askForAddress(sent: Sent, breakpoint: B, offset: Int, timeLeftMs: () -> Long): Boolean {
        while (true) {
            synchronized(sentBreakpoints) {
                if (sent.isObsolete || sent.isDecided) return false
                if (offset in sent.outcomes) return true
                sent.outcomes[offset] = null
            }
            // Its result does not tell a refusal from a missing answer, so only the callback records the outcome.
            val result = communicator.sendAddressBreakpointChecked(
                encodeGdbstubPc(0, offset.toLong()),
                onlyWhenStopped = changeOnlyWhenStopped,
                timeoutMs = timeLeftMs(),
            ) { recordOutcome(breakpoint, sent, offset, it) }
            if (!result.notSent) return true
            synchronized(sentBreakpoints) { sent.outcomes.remove(offset) }
            // The program may have stopped in between, and whoever handled that stop did not get a turn.
            if (communicator.isRunning) return false
        }
    }

    /** Runs on LLDB's output thread. */
    private fun recordOutcome(breakpoint: B, sent: Sent, offset: Int, outcome: AddressBreakpointOutcome) {
        val isLast = synchronized(sentBreakpoints) {
            outcome.breakpointId?.let { id ->
                ledger.addLineBreakpoint(id)
                if (sent.isObsolete) ledger.parkDeletion(id)
            }
            if (!sent.isObsolete) sent.outcomes[offset] = outcome
            !sent.isAsking && (sent.isObsolete || null !in sent.outcomes.values)
        }
        if (isLast) AppExecutorUtil.getAppExecutorService().execute { decide(breakpoint, sent) }
    }

    /** Reports the result for [sent] if LLDB has answered for all its addresses. */
    private fun decide(breakpoint: B, sent: Sent) {
        if (synchronized(sentBreakpoints) { sent.isObsolete }) {
            // An answer that came too late has parked its deletion.
            deleteRemoved()
            return
        }
        val unwanted: List<Int>
        val result: LineBreakpointResult
        synchronized(sentBreakpoints) {
            if (sent.isObsolete) return
            val offsets = (sent.lookup as? WasmLineLookup.Found)?.offsets ?: return
            val outcomes = offsets.map { sent.outcomes[it] ?: return }
            if (sent.isDecided) return
            sent.isDecided = true
            if (outcomes.all { it.resolved }) {
                // LLDB's own breakpoint could match later and then stop the program twice.
                unwanted = listOfNotNull(sent.id)
                sent.id = null
                sent.isPending = false
                sent.isConfirmed = true
                result = LineBreakpointResult.Set
            } else {
                unwanted = sent.addressIds
                sent.outcomes.clear()
                result = LineBreakpointResult.Rejected(outcomes.firstNotNullOfOrNull { it.error }.orEmpty())
            }
            unwanted.forEach(ledger::markRemoved)
        }
        deleteOrPark(unwanted)
        onResult(breakpoint, sent.location, result)
    }

    /**
     * Deletes only the LLDB breakpoints of [breakpoint]. If an id is not known yet, the late answer parks the deletion for
     * [deleteRemoved]. With [onlyAt], does nothing if it was sent for another file path or line.
     */
    fun remove(breakpoint: B, onlyAt: Pair<String, Int>? = null) {
        synchronized(sentBreakpoints) {
            val sent = sentBreakpoints[breakpoint] ?: return
            if (onlyAt != null && sent.location != onlyAt) return
            sentBreakpoints.remove(breakpoint)
            removedBreakpoints[breakpoint] = sent
            sent.isRemoved = true
            // Parked under the same lock, so that another thread never sees a removed breakpoint that it cannot take back.
            sent.ids.forEach(ledger::parkDeletion)
        }
        deleteRemoved()
    }

    /** Sends the deletions that are parked. While the program runs under [changeOnlyWhenStopped], they stay for the next stop. */
    fun deleteRemoved() {
        if (changeOnlyWhenStopped && communicator.isRunning) return
        ledger.applyParkedDeletions(::delete)
        // The program may have run and stopped in between, and a deletion that was refused meanwhile missed that stop.
        if (!communicator.isRunning) ledger.applyParkedDeletions(::delete)
    }

    /** Deletes the LLDB breakpoints [ids], which are marked as removed, now or at the next stop. */
    private fun deleteOrPark(ids: List<Int>) {
        val unsent = ids.filterNot(::delete)
        if (unsent.isEmpty()) return
        unsent.forEach(ledger::parkDeletion)
        // The program may have stopped in between, and nobody else would apply the deletion at that stop.
        if (!communicator.isRunning) ledger.applyParkedDeletions(::delete)
    }

    /** The live line breakpoint that one of the [ids] of a stop belongs to. */
    fun breakpointFor(ids: List<String>): B? = find(ids) { it.ids }

    /** Like [breakpointFor], but only if the stop is at one of the addresses that [resolvePending] has set. */
    fun setByAddress(ids: List<String>): B? = find(ids) { it.addressIds }

    private fun find(ids: List<String>, idsOf: (Sent) -> List<Int>): B? {
        val numbers = ids.mapNotNull { it.substringBefore('.').toIntOrNull() }
        return synchronized(sentBreakpoints) {
            numbers.firstNotNullOfOrNull { number -> sentBreakpoints.entries.firstOrNull { number in idsOf(it.value) }?.key }
        }
    }

    /**
     * Asks LLDB which breakpoint the program stands on. Sends nothing if the session has no breakpoint of either kind.
     *
     * LLDB does not know the line of a breakpoint for which it found no code. [isAtLine] says whether the program stands on
     * the line of such a breakpoint.
     */
    fun checkFirstStop(timeLeftMs: () -> Long, isAtLine: (path: String, line: Int) -> Boolean): FirstStop<B> {
        if (!ledger.hasLiveBreakpoints) return FirstStop.None
        val atPc = idsFor(LldbQuestion.stoppedAtPc, timeLeftMs()) ?: return FirstStop.None
        if (ledger.ownerOf(atPc) == GdbstubBreakpointLedger.Owner.LIVE) return FirstStop.Address
        breakpointFor(atPc)?.let { return FirstStop.Line(it) }

        // WAMR can stop a few bytes past a line breakpoint. An address breakpoint elsewhere on that line is not reached yet.
        val atLine = idsFor(LldbQuestion.stoppedAtLine, timeLeftMs()) ?: return FirstStop.None
        val unknownToLldb = synchronized(sentBreakpoints) {
            sentBreakpoints.entries.filter { it.value.isPending || it.value.outcomes.isNotEmpty() }
                .associate { it.key to it.value.location }
        }
        // The file name that LLDB gives for such a line can be empty, and then it matches a wrong file. Without [findOffsets],
        // LLDB is the only one to ask.
        find(atLine) { if (it.isPending && findOffsets != null) emptyList() else listOfNotNull(it.id) }?.let { return FirstStop.Line(it) }
        return unknownToLldb.entries.firstOrNull { isAtLine(it.value.first, it.value.second) }?.let { FirstStop.Line(it.key) }
            ?: FirstStop.None
    }

    /** Like the other [checkFirstStop], for a session in which only LLDB knows source lines. */
    fun checkFirstStop(timeLeftMs: () -> Long): FirstStop<B> = checkFirstStop(timeLeftMs) { _, _ -> false }

    private fun idsFor(question: LldbQuestion, timeoutMs: Long): List<String>? =
        communicator.ask(question, timeoutMs)?.matchingBreakpointIds?.map { it.toString() }

    private fun delete(id: Int): Boolean = communicator.removeBreakpointById(id, changeOnlyWhenStopped)
}
