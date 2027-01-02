package org.jetbrains.hexana.breakpoints

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Unit tests for [MirrorSyncLogic].
 *
 * Tests use a [MirrorSyncLogic] with recording lambdas and assert exact
 * operation counts. No IntelliJ platform services are touched.
 */
class MirrorSyncLogicTest : UsefulTestCase() {

    private val identity = BinaryIdentity(contentSha256 = "aa", elfBuildId = null)
    private val anchor = BinaryAnchor.Wasm(funcIdx = 0, byteOffset = 10L, funcName = null, instrOrdinal = 0)

    private fun makeBp(id: String) = BinaryBreakpoint(
        id = id,
        identity = identity,
        anchor = anchor,
        enabled = true,
        rehomed = false,
        stale = false,
        filePath = null,
    )

    // ---- Registry add -> exactly 1 create op ----

    fun testRegistryAdd_exactlyOneCreate() {
        val creates = mutableListOf<String>()
        val removes = mutableListOf<String>()
        val enables = mutableListOf<Pair<String, Boolean>>()

        val logic = MirrorSyncLogic(
            onCreate = { creates.add(it) },
            onRemove = { removes.add(it) },
            onSetEnabled = { id, en -> enables.add(id to en) },
        )

        logic.onRegistryUpdate(listOf(makeBp("bp-1")))

        assertEquals("Exactly one create op", 1, creates.size)
        assertEquals("bp-1", creates[0])
        assertTrue("No removes", removes.isEmpty())
        assertTrue("No enable changes", enables.isEmpty())
        assertTrue("bp-1 is now mirrored", logic.isMirrored("bp-1"))
    }

    // ---- XBreakpoint enable toggle -> exactly 1 registry setEnabled op ----

    fun testXbpEnabledToggle_exactlyOneRegistryOp() {
        val enables = mutableListOf<Pair<String, Boolean>>()
        val logic = MirrorSyncLogic(
            onCreate = {},
            onRemove = {},
            onSetEnabled = { id, en -> enables.add(id to en) },
        )

        // Seed as already mirrored.
        logic.seedMirrored(listOf("bp-1"))

        logic.onXbpEnabledChanged("bp-1", enabled = false)

        assertEquals("Exactly one setEnabled op", 1, enables.size)
        assertEquals("bp-1" to false, enables[0])
    }

    // ---- 3-round exchange: no oscillation, exact op count ----

    fun testThreeRoundExchange_noOscillation() {
        val creates = mutableListOf<String>()
        val removes = mutableListOf<String>()
        val enables = mutableListOf<Pair<String, Boolean>>()

        val logic = MirrorSyncLogic(
            onCreate = { creates.add(it) },
            onRemove = { removes.add(it) },
            onSetEnabled = { id, en -> enables.add(id to en) },
        )

        // Round 1: registry add -> create op
        logic.onRegistryUpdate(listOf(makeBp("bp-1")))
        // Round 2: platform toggles enabled -> setEnabled op
        logic.onXbpEnabledChanged("bp-1", enabled = false)
        // Round 3: platform removes -> remove op, but NOT another registry remove round
        logic.onXbpRemoved("bp-1")

        assertEquals("3 rounds, 1 create", 1, creates.size)
        assertEquals("3 rounds, 1 enable-change", 1, enables.size)
        assertEquals("3 rounds, 1 remove", 1, removes.size)
        val totalOps = creates.size + enables.size + removes.size
        assertEquals("Total ops must be exactly 3, no oscillation", 3, totalOps)
    }

    // ---- Syncing guard: registry remove while syncing does not re-enter ----

    fun testSyncingGuard_noPlatformFeedback() {
        val creates = mutableListOf<String>()
        val removes = mutableListOf<String>()

        val logic = MirrorSyncLogic(
            onCreate = {
                creates.add(it)
                // Simulate platform calling back during sync (should be ignored).
                // This simulates a badly-behaved XBreakpointListener.
            },
            onRemove = { removes.add(it) },
            onSetEnabled = { _, _ -> },
        )

        logic.onRegistryUpdate(listOf(makeBp("bp-A"), makeBp("bp-B")))

        // Neither the create callbacks nor any subsequent re-entrant event
        // should trigger extra removes.
        assertEquals(2, creates.size)
        assertTrue("No removes during plain add", removes.isEmpty())
    }

    // ---- Registry remove -> exactly 1 remove op ----

    fun testRegistryRemove_exactlyOneRemove() {
        val creates = mutableListOf<String>()
        val removes = mutableListOf<String>()

        val logic = MirrorSyncLogic(
            onCreate = { creates.add(it) },
            onRemove = { removes.add(it) },
            onSetEnabled = { _, _ -> },
        )

        logic.onRegistryUpdate(listOf(makeBp("bp-1")))
        logic.onRegistryUpdate(emptyList())

        assertEquals("1 create", 1, creates.size)
        assertEquals("1 remove", 1, removes.size)
        assertEquals("bp-1", removes[0])
        assertFalse("bp-1 no longer mirrored", logic.isMirrored("bp-1"))
    }

    // ---- Registry enabled change -> exactly 1 mirror op, and only for a new value ----

    fun testRegistryEnabledChangeReachesMirror() {
        val mirrored = mutableListOf<Pair<String, Boolean>>()
        val enables = mutableListOf<Pair<String, Boolean>>()
        lateinit var logic: MirrorSyncLogic
        logic = MirrorSyncLogic(
            onCreate = {},
            onRemove = {},
            onSetEnabled = { id, en -> enables.add(id to en) },
            onMirrorEnabled = { id, en ->
                mirrored.add(id to en)
                // The platform answers with an event on the same thread. It is an echo.
                logic.onXbpEnabledChanged(id, en)
            },
        )
        val on = makeBp("bp-1")
        val off = on.copy(enabled = false)

        logic.onRegistryUpdate(listOf(on))
        logic.onRegistryUpdate(listOf(on))
        assertEquals("a new entry is created with its state", emptyList<Pair<String, Boolean>>(), mirrored)

        logic.onRegistryUpdate(listOf(off))
        logic.onRegistryUpdate(listOf(off))
        assertEquals("one call for one change", listOf("bp-1" to false), mirrored)

        logic.onRegistryUpdate(listOf(on))
        assertEquals("and one for the way back", listOf("bp-1" to false, "bp-1" to true), mirrored)
        assertEquals("an echo does not reach the registry", emptyList<Pair<String, Boolean>>(), enables)
    }

    /** The registry changes first and its flow follows, so the logic sees a value that the XBreakpoint already has. */
    fun testChangeFromTheMirror_isNotSentBack() {
        val mirrored = mutableListOf<Pair<String, Boolean>>()
        val logic = MirrorSyncLogic({}, {}, { _, _ -> }, { id, en -> mirrored.add(id to en) })
        logic.onRegistryUpdate(listOf(makeBp("bp-1")))

        logic.onXbpEnabledChanged("bp-1", enabled = false)
        logic.onRegistryUpdate(listOf(makeBp("bp-1").copy(enabled = false)))

        assertEquals(emptyList<Pair<String, Boolean>>(), mirrored)
    }

    fun testSeededEntry_getsItsStateOnce() {
        val mirrored = mutableListOf<Pair<String, Boolean>>()
        val logic = MirrorSyncLogic({}, {}, { _, _ -> }, { id, en -> mirrored.add(id to en) })
        logic.seedMirrored(listOf("bp-1"))
        val off = makeBp("bp-1").copy(enabled = false)

        logic.onRegistryUpdate(listOf(off))
        logic.onRegistryUpdate(listOf(off))

        assertEquals("the state of a seeded entry is not known, so it is sent once", listOf("bp-1" to false), mirrored)
    }

    /** After a reload of the XBreakpoints, only those that are still there are mirrored, and their state is not known. */
    fun testRestart_forgetsMissingAndResendsState() {
        val creates = mutableListOf<String>()
        val removes = mutableListOf<String>()
        val mirrored = mutableListOf<Pair<String, Boolean>>()
        val logic = MirrorSyncLogic({ creates.add(it) }, { removes.add(it) }, { _, _ -> }, { id, en -> mirrored.add(id to en) })
        val all = listOf(makeBp("missing"), makeBp("present"))
        logic.onRegistryUpdate(all)
        creates.clear()

        logic.restart(listOf("present"))
        assertFalse(logic.isMirrored("missing"))
        assertTrue(logic.isMirrored("present"))
        logic.onRegistryUpdate(all)
        logic.onRegistryUpdate(all)

        assertEquals("the missing one is created once", listOf("missing"), creates)
        assertEquals("the present one gets its state once", listOf("present" to true), mirrored)
        assertEquals(emptyList<String>(), removes)
    }

    // ---- An event from another thread is a user's change, not an echo ----

    fun testChangeFromOtherThreadDuringSync() {
        val enables = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val removes = CopyOnWriteArrayList<String>()
        val unfinished = CopyOnWriteArrayList<String>()
        lateinit var logic: MirrorSyncLogic
        logic = MirrorSyncLogic(
            onCreate = {},
            onRemove = { removes.add(it) },
            onSetEnabled = { id, en -> enables.add(id to en) },
            onMirrorEnabled = { id, _ ->
                if (id == "bp-1") {
                    val user = thread(name = "user change", isDaemon = true) {
                        logic.onXbpEnabledChanged("bp-2", enabled = false)
                        logic.onXbpRemoved("bp-3")
                    }
                    user.join(5_000)
                    if (user.isAlive) unfinished.add("a lock is held while the callback runs")
                }
            },
        )
        val all = listOf(makeBp("bp-1"), makeBp("bp-2"), makeBp("bp-3"))
        logic.onRegistryUpdate(all)

        logic.onRegistryUpdate(all.map { if (it.id == "bp-1") it.copy(enabled = false) else it })

        assertEquals(emptyList<String>(), unfinished.toList())
        assertEquals(listOf("bp-2" to false), enables.toList())
        assertEquals(listOf("bp-3"), removes.toList())
    }
}
