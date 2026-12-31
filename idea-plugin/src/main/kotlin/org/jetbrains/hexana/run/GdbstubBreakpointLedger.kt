package org.jetbrains.hexana.run

/**
 * Every LLDB breakpoint id of one debug-server session: a live address breakpoint, a live line breakpoint, or removed.
 * Also holds the deletions that wait for the next stop. Thread-safe; its lock is never held while a command is sent.
 */
class GdbstubBreakpointLedger {
    enum class Owner { LIVE, REMOVED, NOT_OURS }

    enum class StopAction { PRESENT, RESUME, CONTINUE_AS_BEFORE }

    /** [address] is `null` for a line breakpoint, and for an id that was never live. */
    private class Entry(val address: ULong?, var isRemoved: Boolean = false)

    private val lock = Any()
    private val entries = HashMap<Int, Entry>()
    private val parkedDeletions = LinkedHashSet<Int>()

    /** `true` if the session has a live breakpoint of either kind. */
    val hasLiveBreakpoints: Boolean
        get() = synchronized(lock) { entries.values.any { !it.isRemoved } }

    /** Records [id] as a live breakpoint at the LLDB [address]. */
    fun addAddressBreakpoint(id: Int, address: ULong) {
        synchronized(lock) { entries[id] = Entry(address) }
    }

    /** Records [id] as a live line breakpoint. */
    fun addLineBreakpoint(id: Int) {
        synchronized(lock) { entries[id] = Entry(address = null) }
    }

    /**
     * Marks [id] as removed. It stays removed until the session ends, unless [takeOverParkedDeletion] or
     * [takeOverParkedDeletions] revives it.
     */
    fun markRemoved(id: Int) {
        synchronized(lock) { entries.getOrPut(id) { Entry(address = null) }.isRemoved = true }
    }

    /** Marks [id] as removed and keeps its deletion for [applyParkedDeletions]. */
    fun parkDeletion(id: Int) {
        synchronized(lock) {
            markRemoved(id)
            parkedDeletions += id
        }
    }

    /** Cancels a parked deletion at [address] and returns its id, which is live again; `null` if there is none. */
    fun takeOverParkedDeletion(address: ULong): Int? = synchronized(lock) {
        val id = parkedDeletions.firstOrNull { entries[it]?.address == address } ?: return null
        parkedDeletions -= id
        entries.getValue(id).isRemoved = false
        id
    }

    /**
     * Cancels the parked deletions of all [ids], which are live again. Returns `false` and changes nothing if [ids] is empty
     * or the deletion of one of them is not parked.
     */
    fun takeOverParkedDeletions(ids: List<Int>): Boolean = synchronized(lock) {
        if (!areDeletionsParked(ids)) return false
        parkedDeletions.removeAll(ids.toSet())
        ids.forEach { entries.getValue(it).isRemoved = false }
        true
    }

    /** `true` if [takeOverParkedDeletions] would revive [ids]. */
    fun areDeletionsParked(ids: List<Int>): Boolean = synchronized(lock) { ids.isNotEmpty() && parkedDeletions.containsAll(ids) }

    /** Passes each parked id to [delete] once. An id is parked again if [delete] returns `false` (not sent). */
    fun applyParkedDeletions(delete: (Int) -> Boolean) {
        val attempted = HashSet<Int>()
        while (true) {
            // Each id is taken out under the lock, so two callers never send the same deletion.
            val id = synchronized(lock) {
                parkedDeletions.firstOrNull { it !in attempted }?.also { parkedDeletions -= it }
            } ?: return
            attempted += id
            if (!delete(id)) parkDeletion(id)
        }
    }

    /** Whose stop is it? [ids] are LLDB's ids with the location, such as `1.1`. */
    fun ownerOf(ids: List<String>): Owner = synchronized(lock) {
        val stopEntries = ids.map { id -> id.substringBefore('.').toIntOrNull()?.let(entries::get) }
        when {
            stopEntries.any { it != null && !it.isRemoved && it.address != null } -> Owner.LIVE
            stopEntries.isNotEmpty() && stopEntries.all { it != null && it.isRemoved } -> Owner.REMOVED
            else -> Owner.NOT_OURS
        }
    }

    /** What to do with a stop that has these [ids]. */
    fun actionFor(ids: List<String>, lastRunCommandWasStep: Boolean): StopAction = when (ownerOf(ids)) {
        Owner.LIVE -> StopAction.PRESENT
        // A step that ends on a removed breakpoint must not turn into a run.
        Owner.REMOVED -> if (lastRunCommandWasStep) StopAction.PRESENT else StopAction.RESUME
        Owner.NOT_OURS -> StopAction.CONTINUE_AS_BEFORE
    }

    /** `true` if the program ran into a live address breakpoint. A step that ends on one is still a step. */
    fun isAddressBreakpointHit(ids: List<String>, lastRunCommandWasStep: Boolean): Boolean =
        !lastRunCommandWasStep && ownerOf(ids) == Owner.LIVE
}
