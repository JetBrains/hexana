package org.jetbrains.hexana.breakpoints

import com.intellij.testFramework.UsefulTestCase
import kotlinx.coroutines.runBlocking
import org.jetbrains.hexana.run.AddressBreakpointOutcome
import org.jetbrains.hexana.run.GdbstubBreakpointLedger
import org.jetbrains.hexana.run.GdbstubBreakpointLedger.Owner
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.MaterializationResult

/** The address breakpoint commands without LLDB. Like the communicator, it sends nothing if the program runs and must not. */
internal class FakeLldb(var outcome: AddressBreakpointOutcome) : GdbstubBreakpointPort {
    override var isRunning = false
    val setAddresses = mutableListOf<ULong>()
    val deletedIds = mutableListOf<Int>()
    val timeouts = mutableListOf<Long>()

    /** While `false`, a question times out, and its answer comes with [answerLate]. */
    var answersInTime = true
    private val openQuestions = mutableListOf<(AddressBreakpointOutcome) -> Unit>()

    /** Runs right after a change was refused because the program runs. */
    var afterRefusal: () -> Unit = {}

    /** Runs while a change is being sent. */
    var whileSending: () -> Unit = {}

    override fun set(
        address: ULong,
        onlyWhenStopped: Boolean,
        timeoutMs: Long,
        onAnswer: (AddressBreakpointOutcome) -> Unit,
    ): AddressBreakpointOutcome {
        if (onlyWhenStopped && isRunning) {
            afterRefusal()
            return AddressBreakpointOutcome(breakpointId = null, resolved = false, error = null, notSent = true)
        }
        setAddresses += address
        timeouts += timeoutMs
        whileSending()
        if (!answersInTime) {
            openQuestions += onAnswer
            return AddressBreakpointOutcome(breakpointId = null, resolved = false, error = NO_ANSWER)
        }
        onAnswer(outcome)
        return outcome
    }

    override fun delete(id: Int, onlyWhenStopped: Boolean): Boolean {
        if (onlyWhenStopped && isRunning) {
            afterRefusal()
            return false
        }
        deletedIds += id
        whileSending()
        return true
    }

    fun answerLate(outcome: AddressBreakpointOutcome) = openQuestions.removeFirst()(outcome)

    companion object {
        const val NO_ANSWER = "LLDB did not answer in time"
    }
}

class GdbstubWasmMaterializerTest : UsefulTestCase() {

    private val identity = BinaryIdentity(contentSha256 = "aabb", elfBuildId = null)
    private val ledger = GdbstubBreakpointLedger()

    private fun wasmBp(byteOffset: Long, id: String = "bp-1"): BinaryBreakpoint =
        BinaryBreakpoint(
            id = id, identity = identity,
            anchor = BinaryAnchor.Wasm(funcIdx = 1, byteOffset = byteOffset, funcName = "f", instrOrdinal = 0),
            enabled = true, rehomed = false, stale = false, filePath = null,
        )

    private fun nativeBp(): BinaryBreakpoint =
        BinaryBreakpoint(
            id = "bp-n", identity = identity,
            anchor = BinaryAnchor.Native(virtualAddress = 0x1000u, symbolName = null, offsetInSymbol = 0u),
            enabled = true, rehomed = false, stale = false, filePath = null,
        )

    private fun materializer(
        fake: FakeLldb,
        moduleId: Int = 0,
        runtimeName: String = "wamr",
        changeOnlyWhenStopped: Boolean = false,
    ) = GdbstubWasmMaterializer(runtimeName, fake, ledger, changeOnlyWhenStopped, { REPLY_LIMIT_MS }) { moduleId }

    private fun wasmtime(fake: FakeLldb) = materializer(fake, runtimeName = "wasmtime", changeOnlyWhenStopped = true)

    fun testPcEncoding_moduleId0() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 1, resolved = true, error = null))
        materializer(fake, moduleId = 0).materialize(wasmBp(0x1A2)) { }
        assertEquals(listOf(0x40000000000001A2uL), fake.setAddresses)
    }

    fun testPcEncoding_moduleId2() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 1, resolved = true, error = null))
        materializer(fake, moduleId = 2).materialize(wasmBp(0x1A2)) { }
        assertEquals(listOf(0x40000002000001A2uL), fake.setAddresses)
    }

    fun testResolved_reportsVerified() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 3, resolved = true, error = null))
        val reports = mutableListOf<MaterializationResult>()
        materializer(fake).materialize(wasmBp(0x10)) { reports += it }
        assertEquals(listOf<MaterializationResult>(MaterializationResult.Verified), reports)
        assertEquals(listOf(REPLY_LIMIT_MS), fake.timeouts)
    }

    fun testPending_reportsDegraded_withRuntimeName() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 3, resolved = false, error = null))
        val reports = mutableListOf<MaterializationResult>()
        materializer(fake, runtimeName = "wasmtime").materialize(wasmBp(0x10)) { reports += it }
        assertEquals(1, reports.size)
        val degraded = reports[0] as MaterializationResult.Degraded
        assertEquals("wasmtime", degraded.runtimeName)
        assertEquals("address breakpoint pending in wasmtime", degraded.resolvedDescription)
    }

    fun testError_reportsFailed() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = null, resolved = false, error = "error: boom"))
        val reports = mutableListOf<MaterializationResult>()
        materializer(fake).materialize(wasmBp(0x10)) { reports += it }
        assertEquals(listOf<MaterializationResult>(MaterializationResult.Failed("error: boom")), reports)
    }

    fun testNativeAnchor_reportsFailed_withoutSettingBreakpoint() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 1, resolved = true, error = null))
        val reports = mutableListOf<MaterializationResult>()
        materializer(fake).materialize(nativeBp()) { reports += it }
        assertEquals(1, reports.size)
        assertTrue(reports[0] is MaterializationResult.Failed)
        assertEmpty(fake.setAddresses)
    }

    fun testDematerialize_deletesTheParsedLldbId() = runBlocking {
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 7, resolved = true, error = null))
        val m = materializer(fake)
        val bp = wasmBp(0x10)
        m.materialize(bp) { }
        m.dematerialize(bp)
        assertEquals(listOf(7), fake.deletedIds)
    }

    fun testDematerialize_withoutParsedId_deletesNothing() = runBlocking {
        val fake = FakeLldb(
            AddressBreakpointOutcome(breakpointId = null, resolved = false, error = "LLDB did not confirm the breakpoint"),
        )
        val m = materializer(fake)
        val bp = wasmBp(0x10)
        m.materialize(bp) { }
        m.dematerialize(bp)
        assertEmpty(fake.deletedIds)
    }

    // ---- Changes while the program runs ----

    fun testAddedWhileRunning_isSetAtTheNextStop() = runBlocking {
        val fake = FakeLldb(verified(1)).apply { isRunning = true }
        val reports = mutableListOf<MaterializationResult>()
        val m = wasmtime(fake)
        m.materialize(wasmBp(0x10)) { reports += it }
        assertEquals(listOf<MaterializationResult>(PARKED), reports)
        assertEmpty(fake.setAddresses)

        m.applyParkedChanges()
        assertEmpty("still running, stays parked", fake.setAddresses)

        fake.isRunning = false
        repeat(2) { m.applyParkedChanges() }
        assertEquals(listOf(0x4000000000000010uL), fake.setAddresses)
        assertEquals(MaterializationResult.Verified, reports.last())
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("1.1")))
    }

    fun testAddedAndRemovedWhileRunning_isNeverSet() = runBlocking {
        val fake = FakeLldb(verified(1)).apply { isRunning = true }
        val m = wasmtime(fake)
        m.materialize(wasmBp(0x10)) { }
        m.dematerialize(wasmBp(0x10))
        fake.isRunning = false
        m.applyParkedChanges()
        assertEmpty(fake.setAddresses)
        assertEmpty(fake.deletedIds)
    }

    fun testRemovedWhileRunning_isDeletedAtTheNextStop_butItsHitIsNotOursAtOnce() = runBlocking {
        val fake = FakeLldb(verified(1))
        val m = wasmtime(fake)
        m.materialize(wasmBp(0x10)) { }
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("1.1")))

        fake.isRunning = true
        m.dematerialize(wasmBp(0x10))
        assertEmpty(fake.deletedIds)
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("1.1")))

        fake.isRunning = false
        repeat(2) { m.applyParkedChanges() }
        assertEquals(listOf(1), fake.deletedIds)
    }

    /** Disable and enable, or remove and set again: the second breakpoint has a new id in the IDE. */
    fun testAddedWhereADeletionIsParked_takesOverTheLldbBreakpoint() = runBlocking {
        val fake = FakeLldb(verified(1))
        val m = wasmtime(fake)
        m.materialize(wasmBp(0x10)) { }
        fake.isRunning = true
        m.dematerialize(wasmBp(0x10))

        val reports = mutableListOf<MaterializationResult>()
        m.materialize(wasmBp(0x10, id = "bp-2")) { reports += it }
        assertEquals(listOf<MaterializationResult>(MaterializationResult.Verified), reports)
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("1.1")))

        fake.isRunning = false
        m.applyParkedChanges()
        assertEmpty(fake.deletedIds)
        assertSize(1, fake.setAddresses)

        m.dematerialize(wasmBp(0x10, id = "bp-2"))
        assertEquals("the new breakpoint owns the id", listOf(1), fake.deletedIds)
    }

    /** Nobody else applies the change if the stop came between the refusal and the parking. */
    fun testStopBetweenRefusalAndParking_appliesTheChangeOnce() = runBlocking {
        val fake = FakeLldb(verified(1))
        fake.afterRefusal = { fake.isRunning = false }
        val m = wasmtime(fake)
        val reports = mutableListOf<MaterializationResult>()

        fake.isRunning = true
        m.materialize(wasmBp(0x10)) { reports += it }
        assertSize(1, fake.setAddresses)
        assertEquals(MaterializationResult.Verified, reports.last())

        fake.isRunning = true
        m.dematerialize(wasmBp(0x10))
        assertEquals(listOf(1), fake.deletedIds)

        m.applyParkedChanges()
        assertSize(1, fake.setAddresses)
        assertSize(1, fake.deletedIds)
    }

    fun testTwoCallersAtTheSameStop_sendEachChangeOnce() = runBlocking {
        val fake = FakeLldb(verified(1))
        val m = wasmtime(fake)
        fake.isRunning = true
        m.materialize(wasmBp(0x10)) { }
        fake.isRunning = false
        fake.whileSending = { m.applyParkedChanges() }
        m.applyParkedChanges()
        assertSize(1, fake.setAddresses)
    }

    /** The one difference of WAMR. */
    fun testWithoutTheFlag_changesAreSentWhileRunning() = runBlocking {
        val fake = FakeLldb(verified(1)).apply { isRunning = true }
        val m = materializer(fake, changeOnlyWhenStopped = false)
        val reports = mutableListOf<MaterializationResult>()
        m.materialize(wasmBp(0x10)) { reports += it }
        assertEquals(listOf<MaterializationResult>(MaterializationResult.Verified), reports)
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("1.1")))
        m.dematerialize(wasmBp(0x10))
        assertEquals(listOf(1), fake.deletedIds)
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("1.1")))
    }

    // ---- Late answers and errors ----

    fun testLateAnswer_turnsFailedIntoVerified_withItsOwnId() = runBlocking {
        val fake = FakeLldb(verified(1)).apply { answersInTime = false }
        val m = wasmtime(fake)
        val first = mutableListOf<MaterializationResult>()
        val second = mutableListOf<MaterializationResult>()
        m.materialize(wasmBp(0x10)) { first += it }
        m.materialize(wasmBp(0x20, id = "bp-2")) { second += it }
        assertEquals(listOf<MaterializationResult>(MaterializationResult.Failed(FakeLldb.NO_ANSWER)), first)

        fake.isRunning = true
        fake.answerLate(verified(4))
        fake.answerLate(verified(5))
        assertEquals(MaterializationResult.Verified, first.last())
        assertEquals(MaterializationResult.Verified, second.last())
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("4.1")))

        fake.isRunning = false
        m.dematerialize(wasmBp(0x20, id = "bp-2"))
        assertEquals(listOf(5), fake.deletedIds)
    }

    fun testLateAnswerAfterRemoval_isDeletedAtTheNextStop() = runBlocking {
        val fake = FakeLldb(verified(1)).apply { answersInTime = false }
        val m = wasmtime(fake)
        val reports = mutableListOf<MaterializationResult>()
        m.materialize(wasmBp(0x10)) { reports += it }
        m.dematerialize(wasmBp(0x10))
        fake.answerLate(verified(4))

        assertEmpty("the output thread must not send commands", fake.deletedIds)
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("4.1")))
        assertDoesntContain(reports, MaterializationResult.Verified)
        repeat(2) { m.applyParkedChanges() }
        assertEquals(listOf(4), fake.deletedIds)
    }

    fun testErrorWithAnId_deletesTheBreakpoint() = runBlocking {
        val error = "LLDB could not set the breakpoint in the program"
        val fake = FakeLldb(AddressBreakpointOutcome(breakpointId = 5, resolved = false, error = error))
        val m = wasmtime(fake)
        val reports = mutableListOf<MaterializationResult>()
        m.materialize(wasmBp(0x10)) { reports += it }
        assertEquals(MaterializationResult.Failed(error), reports.last())
        assertEquals(listOf(5), fake.deletedIds)
        assertEquals(Owner.REMOVED, ledger.ownerOf(listOf("5.1")))

        m.dematerialize(wasmBp(0x10))
        m.applyParkedChanges()
        assertEquals("deleted once", listOf(5), fake.deletedIds)
    }

    private fun verified(id: Int) = AddressBreakpointOutcome(breakpointId = id, resolved = true, error = null)

    private companion object {
        const val REPLY_LIMIT_MS = 1_234L
        val PARKED = MaterializationResult.Degraded("wasmtime", "will be set when the program stops next")
    }
}
