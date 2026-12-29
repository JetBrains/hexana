package org.jetbrains.hexana.run

/**
 * The line breakpoints of one debug-server session and their LLDB ids. [B] is the IDE's breakpoint.
 *
 * With [changeOnlyWhenStopped], a deletion waits in the [ledger] while the program runs, and [send] sends nothing.
 */
class GdbstubLineBreakpoints<B : Any>(
    private val ledger: GdbstubBreakpointLedger,
    private val communicator: LldbCommunicator,
    private val changeOnlyWhenStopped: Boolean,
) {
    /** The user's breakpoint at the first stop after connecting. */
    sealed interface FirstStop<out B> {
        data class Line<B>(val breakpoint: B) : FirstStop<B>
        data object Address : FirstStop<Nothing>
        data object None : FirstStop<Nothing>
    }

    /** A file path and a line, 1-based. */
    private class Sent(val location: Pair<String, Int>) {
        var id: Int? = null
        var isRemoved = false
    }

    /** What was sent and not removed. Guarded by itself; never locked while a command is sent. */
    private val sentBreakpoints = HashMap<B, Sent>()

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
     * Does nothing if [breakpoint] was sent before and not removed.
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
        synchronized(sentBreakpoints) { if (sentBreakpoints.putIfAbsent(breakpoint, sent) != null) return null }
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
            val isRemoved = synchronized(sentBreakpoints) {
                answer.breakpointId?.let { id ->
                    sent.id = id
                    ledger.addLineBreakpoint(id)
                    if (sent.isRemoved) ledger.parkDeletion(id)
                }
                sent.isRemoved
            }
            if (!isRemoved) onAnswer(lineBreakpointOutcome(answer))
        }
        // The program may have stopped in between, and whoever handled that stop found the breakpoint reserved here.
        if (!isWritten && !communicator.isRunning) return send(breakpoint, filePath, line, timeoutMs, onAnswer)
        return answer
    }

    /**
     * Deletes only the LLDB breakpoint of [breakpoint]. If its id is not known yet, the late answer parks the deletion.
     * With [onlyAt], does nothing if it was sent for another file path or line.
     */
    fun remove(breakpoint: B, onlyAt: Pair<String, Int>? = null) {
        val id = synchronized(sentBreakpoints) {
            val sent = sentBreakpoints[breakpoint] ?: return
            if (onlyAt != null && sent.location != onlyAt) return
            sentBreakpoints.remove(breakpoint)
            sent.isRemoved = true
            sent.id?.also(ledger::markRemoved)
        } ?: return
        if (delete(id)) return
        ledger.parkDeletion(id)
        // The program may have stopped in between, and nobody else would apply the deletion at that stop.
        if (!communicator.isRunning) ledger.applyParkedDeletions(::delete)
    }

    /** The live line breakpoint that one of the [ids] of a stop belongs to. */
    fun breakpointFor(ids: List<String>): B? {
        val numbers = ids.mapNotNull { it.substringBefore('.').toIntOrNull() }
        return synchronized(sentBreakpoints) {
            numbers.firstNotNullOfOrNull { number -> sentBreakpoints.entries.firstOrNull { it.value.id == number }?.key }
        }
    }

    /** Asks LLDB which breakpoint the program stands on. Sends nothing if the session has no breakpoint of either kind. */
    fun checkFirstStop(timeLeftMs: () -> Long): FirstStop<B> {
        if (!ledger.hasLiveBreakpoints) return FirstStop.None
        val atPc = idsFor(LldbQuestion.stoppedAtPc, timeLeftMs()) ?: return FirstStop.None
        if (ledger.ownerOf(atPc) == GdbstubBreakpointLedger.Owner.LIVE) return FirstStop.Address
        breakpointFor(atPc)?.let { return FirstStop.Line(it) }

        // WAMR can stop a few bytes past a line breakpoint. An address breakpoint elsewhere on that line is not reached yet.
        val atLine = idsFor(LldbQuestion.stoppedAtLine, timeLeftMs()) ?: return FirstStop.None
        return breakpointFor(atLine)?.let { FirstStop.Line(it) } ?: FirstStop.None
    }

    private fun idsFor(question: LldbQuestion, timeoutMs: Long): List<String>? =
        communicator.ask(question, timeoutMs)?.matchingBreakpointIds?.map { it.toString() }

    private fun delete(id: Int): Boolean = communicator.removeBreakpointById(id, changeOnlyWhenStopped)
}
