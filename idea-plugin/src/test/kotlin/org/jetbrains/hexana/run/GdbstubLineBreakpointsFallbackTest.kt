package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import kotlinx.coroutines.runBlocking
import org.jetbrains.hexana.breakpoints.GdbstubWasmMaterializer
import org.jetbrains.hexana.run.GdbstubBreakpointLedger.Owner
import org.jetbrains.hexana.run.ScriptedLldb.Companion.OUTPUT_THREAD
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import org.jetbrains.hexana.run.ScriptedLldb.Companion.WAIT_MS
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.MaterializationResult
import org.jetbrains.hexana.shared.WasmLineLookup
import org.jetbrains.hexana.shared.WasmLineLookup.Found
import org.jetbrains.hexana.shared.WasmLineLookup.NotFound
import org.jetbrains.hexana.shared.WasmLineLookup.Reason
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A line breakpoint for which LLDB finds no code gets address breakpoints from the module's own line table. */
class GdbstubLineBreakpointsFallbackTest : UsefulTestCase() {

    private lateinit var lldb: ScriptedLldb
    private lateinit var lldbBreakpoints: PlainLldbBreakpoints
    private val ledger = GdbstubBreakpointLedger()

    private data class Result(val breakpoint: String, val location: Pair<String, Int>, val result: LineBreakpointResult)

    private val results = CopyOnWriteArrayList<Result>()
    private val resultThreads = CopyOnWriteArrayList<String>()

    /** The searches in the module, and what they find. */
    private val searches = CopyOnWriteArrayList<Pair<String, Int>>()

    @Volatile
    private var search: (path: String, line: Int) -> WasmLineLookup? = { _, _ -> Found(listOf(0x3d)) }
    private val latePending = AtomicInteger()

    /** Line numbers for which LLDB finds code, and addresses that it refuses. */
    @Volatile
    private var isResolvedByLldb = false
    private val refusedAddresses = CopyOnWriteArrayList<Int>()

    /** Commands that stay without an answer. The question is in [ScriptedLldb.questions]. */
    @Volatile
    private var isUnanswered: (String) -> Boolean = { false }

    override fun setUp() {
        super.setUp()
        lldb = ScriptedLldb()
        lldbBreakpoints = PlainLldbBreakpoints(lldb)
        lldb.onQuestion = { if (!isUnanswered(it.argument)) answer(it) }
        lldb.onCommand = { lldbBreakpoints.run(it) }
    }

    override fun tearDown() {
        try {
            lldb.close()
        } finally {
            super.tearDown()
        }
    }

    private fun answer(question: ScriptedLldb.Question) {
        when {
            question.kind == "resolved-breakpoints" -> lldb.answerStopCheck(question, *lldbBreakpoints.resolvedIds.toIntArray())
            question.kind != "breakpoint" -> lldb.answerStopCheck(question)
            refusedAddresses.any { question.argument == address(it) } ->
                lldb.stdout("\n" + ScriptedLldb.tagged(question.id, """{"output": "", "error": "$REFUSED"}"""))
            else -> {
                val locations = if (isResolvedByLldb || "--address" in question.argument) 1 else 0
                lldbBreakpoints.locations = locations
                lldbBreakpoints.resolved = locations
                val new = lldbBreakpoints.add(question.argument)
                lldb.answerBreakpoint(question, new.id, new.locations, new.resolved)
            }
        }
    }

    private fun lineBreakpoints(changeOnlyWhenStopped: Boolean = true) = GdbstubLineBreakpoints<String>(
        ledger,
        lldb.communicator,
        changeOnlyWhenStopped,
        findOffsets = { path, line ->
            searches += path to line
            search(path, line)
        },
        onLatePending = { latePending.incrementAndGet() },
    )

    private val lines by lazy { lineBreakpoints() }

    // ---- T11, T12: who sets the breakpoint ----

    fun testNoLocation_isSetByAddress() {
        send("a")
        lines.findPending()
        assertEquals("the search asks LLDB nothing", listOf(SET_A), lldb.commands)
        resolve()

        assertEquals(listOf(SET_A, address(0x3d), "breakpoint delete 1"), lldb.breakpointCommands)
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
        assertEquals("a", lines.setByAddress(listOf("2.1")))
        assertEquals("a", lines.breakpointFor(listOf("2.1")))
        assertNull(lines.setByAddress(listOf("7.1")))

        resolvePendingAgain()
        assertEquals("nothing is left to do", 1, searches.size)
        assertEquals(3, lldb.breakpointCommands.size)
        assertSize(1, results)
    }

    /** Inlined or generic code. */
    fun testLineInSeveralFunctions_isSetInAllOfThem() {
        search = { _, _ -> Found(listOf(0x3d, 0x5c)) }
        setPending("a")

        assertEquals(listOf(SET_A, address(0x3d), address(0x5c), "breakpoint delete 1"), lldb.breakpointCommands)
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
        for (id in listOf("2.1", "3.1")) assertEquals(id, "a", lines.setByAddress(listOf(id)))
    }

    fun testLineThatLldbResolves_isNotSearched() {
        isResolvedByLldb = true
        setPending("a")

        assertEmpty(searches)
        assertEquals(listOf(SET_A), lldb.commands)
        assertEmpty("the answer to the first question has reported it", results)
        assertEquals("a", lines.breakpointFor(listOf("1.1")))
        assertNull(lines.setByAddress(listOf("1.1")))
    }

    fun testErrorOfLldb_isNotSearched() {
        lldb.onQuestion = { lldb.stdout("\n" + ScriptedLldb.tagged(it.id, """{"output": "", "error": "$REFUSED"}""")) }
        setPending("a")
        assertEmpty(searches)
        assertEquals(listOf(SET_A), lldb.breakpointCommands)
    }

    fun testLineThatIsNotFound_isReportedOnce() {
        search = { _, _ -> NotFound(Reason.NO_CODE_ON_LINE) }
        setPending("a")
        repeat(2) { resolvePendingAgain() }

        assertEquals(listOf(Result("a", A, LineBreakpointResult.NotSet(Reason.NO_CODE_ON_LINE))), results)
        assertEquals("the result is kept", listOf(A), searches)
        assertEquals("LLDB keeps its breakpoint, it may find the line later", listOf(SET_A), lldb.breakpointCommands)

        lldbBreakpoints.addLocation(1)
        lldb.sync()
        resolvePendingAgain()
        assertEquals(Result("a", A, LineBreakpointResult.Set), results.last())
        assertEquals(listOf(SET_A), lldb.breakpointCommands)
        assertSize(2, results)
    }

    /** The user ended the session during the search. */
    fun testCancelledSearch_reportsNothing() {
        search = { _, _ -> null }
        setPending("a")
        assertEquals(listOf(A), searches)
        assertEmpty(results)
        assertEquals(listOf(SET_A), lldb.breakpointCommands)
    }

    /** Between the answer and the next question, for example because the program has just loaded the module. */
    fun testLocationThatLldbFindsDuringTheSearch_wins() {
        search = { _, _ ->
            lldbBreakpoints.addLocation(1)
            Found(listOf(0x3d))
        }
        setPending("a")
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
        assertEquals(listOf(SET_A), lldb.breakpointCommands)
        assertNull(lines.setByAddress(listOf("1.1")))
    }

    // ---- T13: removed or moved ----

    fun testRemove_deletesAllAddressBreakpoints() {
        search = { _, _ -> Found(listOf(0x3d, 0x5c)) }
        setPending("a")
        lines.remove("a")

        assertEquals(setOf(1, 2, 3), deletedIds())
        assertNull(lines.breakpointFor(listOf("2.1", "3.1")))
        assertNull(lines.setByAddress(listOf("2.1", "3.1")))
        for (id in listOf("2.1", "3.1")) assertEquals(id, Owner.REMOVED, ledger.ownerOf(listOf(id)))
    }

    fun testRemoveWhileRunning_isParkedForAllAddressBreakpoints() {
        search = { _, _ -> Found(listOf(0x3d, 0x5c)) }
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        assertEquals("only LLDB's own one so far", setOf(1), deletedIds())
        assertEquals("a stop there is not shown", Owner.REMOVED, ledger.ownerOf(listOf("3.1")))

        stopProgram()
        applyParkedDeletions()
        assertEquals(setOf(1, 2, 3), deletedIds())
    }

    // The IDE removes and adds a breakpoint again when something about it changes. That is not a new breakpoint.

    fun testAddedAgainWhileRunning_keepsTheAddressBreakpoints() {
        search = { _, _ -> Found(listOf(0x3d, 0x5c)) }
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        val outcomes = CopyOnWriteArrayList<AddressBreakpointOutcome>()
        lines.send("a", "/src/a.rs", 3, WAIT_MS) { outcomes += it }

        assertTrue(lines.isSent("a"))
        assertEquals("shown as set again", listOf(true), outcomes.map { it.resolved })
        for (id in listOf("2.1", "3.1")) assertEquals(id, "a", lines.setByAddress(listOf(id)))
        stopProgram()
        applyParkedDeletions()
        assertEquals("only LLDB's own one", setOf(1), deletedIds())
        assertEquals("nothing is set twice", 1, lldb.commands.count { it == SET_A })
    }

    fun testAddedAgainWhileRunning_reportsAgainThatItIsNotSet() {
        search = { _, _ -> NotFound(Reason.NO_CODE_ON_LINE) }
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        lines.send("a", "/src/a.rs", 3, WAIT_MS)
        resolvePendingAgain()

        assertTrue(lines.isSent("a"))
        val notSet = Result("a", A, LineBreakpointResult.NotSet(Reason.NO_CODE_ON_LINE))
        assertEquals(listOf(notSet, notSet), results)
        stopProgram()
        applyParkedDeletions()
        assertEmpty(deletedIds())
    }

    /** Between the two halves of a change, another thread may ask whether something waits for the next stop. */
    fun testAddedAgainWhileRunning_isNotNewBeforeItIsSent() {
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        assertFalse(lines.isNew("a", A))
        assertTrue("another line", lines.isNew("a", "/src/a.rs" to 7))
        assertTrue("never sent", lines.isNew("b", "/src/b.rs" to 3))

        lines.send("a", "/src/a.rs", 3, WAIT_MS)
        assertFalse(lines.isNew("a", A))
        lines.remove("a")
        stopProgram()
        applyParkedDeletions()
        assertTrue("LLDB has deleted it", lines.isNew("a", A))
    }

    fun testAddedAtAnotherLineWhileRunning_waitsForTheStop() {
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        lines.send("a", "/src/a.rs", 7, WAIT_MS)

        assertFalse(lines.isSent("a"))
        stopProgram()
        applyParkedDeletions()
        assertEquals(setOf(1, 2), deletedIds())
    }

    fun testAddedAgainAfterTheStop_isSentAgain() {
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        stopProgram()
        applyParkedDeletions()
        send("a")
        assertEquals(2, lldb.commands.count { it == SET_A })
    }

    fun testMove_setsTheNewLineOnly() {
        search = { _, line -> Found(listOf(if (line == 3) 0x3d else 0x5c)) }
        setPending("a")
        lines.remove("a")
        lines.send("a", "/src/a.rs", 7, WAIT_MS)
        lines.findPending()
        resolve()

        assertEquals(listOf(A, "/src/a.rs" to 7), searches)
        assertEquals(listOf(A, "/src/a.rs" to 7).map { Result("a", it, LineBreakpointResult.Set) }, results)
        assertEquals(setOf(1, 2, 3), deletedIds())
        assertEquals("a", lines.setByAddress(listOf("4.1")))
    }

    fun testRemovedDuringTheSearch_isNeitherSetNorReported() {
        search = { _, _ ->
            lines.remove("a")
            Found(listOf(0x3d))
        }
        setPending("a")
        assertEquals(listOf(SET_A, "breakpoint delete 1"), lldb.breakpointCommands)
        assertEmpty(results)
    }

    fun testRemovedBeforeTheAddressIsAnswered_isDeletedAndNotReported() {
        isUnanswered = { "--address" in it }
        send("a")
        lines.findPending()
        val resolving = CompletableFuture.runAsync { resolve() }
        eventually("the address breakpoint is sent") { address(0x3d) in lldb.commands }
        lines.remove("a")
        answer(lldb.questions.last { it.argument == address(0x3d) })
        resolving.get(WAIT_MS, TimeUnit.MILLISECONDS)
        lldb.sync()
        applyParkedDeletions()

        assertEquals(setOf(1, 2), deletedIds())
        assertEmpty(results)
        assertNull(lines.breakpointFor(listOf("2.1")))
    }

    /**
     * The late answer about an address comes during a pause. The program is resumed before the breakpoint can be deleted, and stops
     * again before the refused deletion is parked. Whoever handles that stop finds nothing to delete.
     */
    fun testProgramStopsWhileALateDeletionIsRefused_isDeletedAtThatStop() {
        isUnanswered = { "--address" in it }
        send("a")
        lines.findPending()
        val resolving = Thread { resolve() }.apply { start() }
        eventually("the address breakpoint is sent") { address(0x3d) in lldb.commands }
        lines.remove("a")
        assertEquals(setOf(1), deletedIds())

        stopWhileDeletionIsRefused(resolving) { answer(lldb.questions.last { it.argument == address(0x3d) }) }
        assertEquals("deleted without another stop", setOf(1, 2, OTHER_ID), deletedIds())
        assertEmpty(results)
    }

    /** The same for a breakpoint that the user removes during the pause. */
    fun testProgramStopsWhileTheDeletionOfARemovedBreakpointIsRefused_isDeletedAtThatStop() {
        setPending("a")
        assertEquals(setOf(1), deletedIds())

        val removing = Thread { lines.remove("a") }
        stopWhileDeletionIsRefused(removing) { removing.start() }
        assertEquals("deleted without another stop", setOf(1, 2, OTHER_ID), deletedIds())
    }

    // ---- T14: all or nothing ----

    fun testOneRefusedAddress_deletesTheOtherAndIsNotTriedAgain() {
        search = { _, _ -> Found(listOf(0x3d, 0x5c)) }
        refusedAddresses += 0x5c
        setPending("a")
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Rejected(REFUSED))), results)
        assertEquals("LLDB's own breakpoint stays", setOf(2), deletedIds())
        assertNull(lines.setByAddress(listOf("2.1")))

        resolvePendingAgain()
        assertEquals(1, lldb.commands.count { it == address(0x3d) })
        assertSize(1, results)

        lldbBreakpoints.addLocation(1)
        lldb.sync()
        resolvePendingAgain()
        assertEquals(Result("a", A, LineBreakpointResult.Set), results.last())
    }

    // ---- T15: the program runs ----

    fun testRunningProgram_getsTheAddressAtTheNextStop() {
        send("a")
        lines.findPending()
        lldb.communicator.resume()
        resolve()
        assertEquals(listOf(SET_A), lldb.commands - "continue")
        assertEmpty(results)

        stopProgram()
        resolvePendingAgain()
        assertEquals(listOf(SET_A, address(0x3d), "breakpoint delete 1"), lldb.breakpointCommands)
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
        assertEquals("not searched again", listOf(A), searches)
    }

    /** WAMR accepts changes while the program runs, and it may never stop. */
    fun testRunningProgram_getsTheAddressAtOnce_withoutTheFlag() {
        val lines = lineBreakpoints(changeOnlyWhenStopped = false)
        lldb.communicator.resume()
        assertNotNull(lines.send("a", "/src/a.rs", 3, WAIT_MS))
        lines.findPending()
        lines.resolvePending({ WAIT_MS }, ::record)
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
        assertContainsElements(lldb.commands, address(0x3d))
    }

    // ---- T16: a WAT breakpoint at the same instruction ----

    fun testSharedInstruction_watBreakpointFirst() = runBlocking {
        val wat = watBreakpoints()
        val reports = CopyOnWriteArrayList<MaterializationResult>()
        wat.materialize(watBreakpoint) { reports += it }
        assertEquals(listOf<MaterializationResult>(MaterializationResult.Verified), reports)
        setPending("a")

        assertEquals("the stop is shown once, for the WAT breakpoint", Owner.LIVE, ledger.ownerOf(listOf("1.1", "3.1")))
        assertEquals("a", lines.setByAddress(listOf("1.1", "3.1")))
        wat.dematerialize(watBreakpoint)
        assertEquals("the line breakpoint stays", setOf(1, 2), deletedIds())
        assertEquals("a", lines.setByAddress(listOf("3.1")))
    }

    fun testSharedInstruction_lineBreakpointFirst() = runBlocking {
        val wat = watBreakpoints()
        setPending("a")
        wat.materialize(watBreakpoint) { }
        lines.remove("a")

        assertEquals("the WAT breakpoint stays", setOf(1, 2), deletedIds())
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("3.1")))
        assertNull(lines.setByAddress(listOf("3.1")))
    }

    /** A removed WAT breakpoint may be taken over by a new one at its address. A removed line breakpoint may not. */
    fun testRemovedLineBreakpoint_isNotTakenOverByAWatBreakpoint() = runBlocking {
        val wat = watBreakpoints()
        setPending("a")
        lldb.communicator.resume()
        lines.remove("a")
        val reports = CopyOnWriteArrayList<MaterializationResult>()
        wat.materialize(watBreakpoint) { reports += it }
        assertDoesntContain(reports, MaterializationResult.Verified)

        stopProgram()
        wat.applyParkedChanges()
        assertEquals(MaterializationResult.Verified, reports.last())
        assertEquals(setOf(1, 2), deletedIds())
        assertEquals(Owner.LIVE, ledger.ownerOf(listOf("3.1")))
    }

    // ---- T17: the retry of the first question ----

    /** Whoever handled that stop found the breakpoint reserved, so nobody else would send it. */
    fun testStopRightAfterTheRefusalToSend_sendsTheBreakpoint() {
        // The refusal takes the breakpoint out of the map again, which is the second look at its hash code.
        class Breakpoint {
            var looks = 0
            override fun equals(other: Any?) = this === other
            override fun hashCode(): Int {
                if (++looks == 2) {
                    lldb.stdout(STOP_AT_1)
                    lldb.sync()
                }
                return 1
            }
        }
        val lines = GdbstubLineBreakpoints<Breakpoint>(ledger, lldb.communicator, changeOnlyWhenStopped = true)
        lldb.communicator.resume()
        assertTrue(lldb.communicator.isRunning)

        assertNotNull(lines.send(Breakpoint(), "a.rs", 3, WAIT_MS))
        assertFalse(lldb.communicator.isRunning)
        assertEquals(listOf(SET_A), lldb.breakpointCommands)
    }

    // ---- T28: late answers and two callers ----

    fun testLateAnswerAboutAnAddress_isNoErrorAndDecidesLater() {
        search = { _, _ -> Found(listOf(0x3d, 0x5c)) }
        isUnanswered = { "--address" in it }
        send("a")
        lines.findPending()
        lines.resolvePending({ 100 }, ::record)
        lines.resolvePending({ 100 }, ::record)
        assertEmpty("no mark while an answer is missing", results)
        assertEquals("asked once", 1, lldb.commands.count { it == address(0x3d) })
        assertEquals(1, lldb.commands.count { it == address(0x5c) })

        answer(lldb.questions.last { it.argument == address(0x3d) })
        lldb.sync()
        Thread.sleep(200)
        assertEmpty("the other answer is still missing", results)

        answer(lldb.questions.last { it.argument == address(0x5c) })
        eventually("the breakpoint is shown as set") { results.isNotEmpty() }
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
        assertFalse("LLDB's output is not read meanwhile", OUTPUT_THREAD in resultThreads)
        eventually("LLDB's own breakpoint is deleted") { deletedIds() == setOf(1) }
        assertEquals("a", lines.setByAddress(listOf("3.1")))
    }

    fun testLateRefusalOfAnAddress_isReportedLater() {
        refusedAddresses += 0x3d
        isUnanswered = { "--address" in it }
        send("a")
        lines.findPending()
        lines.resolvePending({ 100 }, ::record)
        assertEmpty(results)

        answer(lldb.questions.last { it.argument == address(0x3d) })
        eventually("the refusal is reported") { results.isNotEmpty() }
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Rejected(REFUSED))), results)
    }

    fun testLateAnswerWithoutLocation_isHandedOver() {
        isUnanswered = { true }
        // Otherwise the short wait below also has to be enough for LLDB to tell that it has Python.
        assertEquals(true, lldb.communicator.hasPython(WAIT_MS))
        assertNull(lines.send("a", "/src/a.rs", 3, timeoutMs = 100))
        assertEquals(0, latePending.get())

        isUnanswered = { false }
        answer(lldb.questions.last { it.argument == SET_A })
        eventually("the late answer is handed over") { latePending.get() == 1 }
        lines.findPending()
        resolve()
        assertEquals(listOf(Result("a", A, LineBreakpointResult.Set)), results)
    }

    fun testAnswerInTimeOrWithALocation_isNotHandedOver() {
        send("a")
        isResolvedByLldb = true
        isUnanswered = { true }
        assertNull(lines.send("b", "/src/b.rs", 3, timeoutMs = 100))
        answer(lldb.questions.last { "b.rs" in it.argument })
        lldb.sync()
        Thread.sleep(200)
        assertEquals(0, latePending.get())
    }

    /** In WAMR a next stop may never come, so the running call has to do the work of the second one too. */
    fun testSecondCallerWhileTheFirstIsBusy_isNotForgotten() {
        isUnanswered = { it == address(0x3d) }
        search = { path, _ -> Found(listOf(if (path == A.first) 0x3d else 0x5c)) }
        send("a")
        lines.findPending()
        val first = CompletableFuture.runAsync { resolve() }
        eventually("the first caller waits for LLDB") { address(0x3d) in lldb.commands }

        send("b")
        lines.findPending()
        lines.resolvePending({ 0 }, ::record)
        answer(lldb.questions.last { it.argument == address(0x3d) })
        first.get(WAIT_MS, TimeUnit.MILLISECONDS)

        assertEquals(setOf("a", "b"), results.filter { it.result == LineBreakpointResult.Set }.map { it.breakpoint }.toSet())
        assertSize(2, results)
        assertEquals(1, lldb.commands.count { it == address(0x3d) })
        assertEquals(1, lldb.commands.count { it == address(0x5c) })
    }

    // ---- Helpers ----

    private fun send(name: String) = assertNotNull(lines.send(name, "/src/$name.rs", 3, WAIT_MS))

    private fun resolve() = lines.resolvePending({ WAIT_MS }, ::record)

    private fun setPending(name: String) {
        lines.send(name, "/src/$name.rs", 3, WAIT_MS)
        lines.findPending()
        resolve()
    }

    /** As at the next stop. */
    private fun resolvePendingAgain() {
        lines.findPending()
        resolve()
    }

    private fun record(breakpoint: String, location: Pair<String, Int>, result: LineBreakpointResult) {
        resultThreads += Thread.currentThread().name
        results += Result(breakpoint, location, result)
    }

    private fun stopProgram() {
        lldb.stdout(STOP_AT_1)
        assertNotNull(lldb.communicator.waitForStopEvent(WAIT_MS))
    }

    private fun applyParkedDeletions() = ledger.applyParkedDeletions { lldb.communicator.removeBreakpointById(it, onlyWhenStopped = true) }

    /**
     * [startDeletion] makes the thread [deleting] delete breakpoint 2 while the program stands. The program is resumed before the
     * command is written, and stops again before the refused deletion is parked. That stop is handled, then [deleting] goes on.
     */
    private fun stopWhileDeletionIsRefused(deleting: Thread, startDeletion: () -> Unit) {
        // While a command is written, no other thread learns whether the program runs, so the deletion has to wait.
        val isDeletionWaiting = CountDownLatch(1)
        val isLedgerLocked = CountDownLatch(1)
        lldb.whenWritten = { command ->
            if (command == "breakpoint delete $OTHER_ID") {
                startDeletion()
                eventually("the deletion has begun") {
                    ledger.ownerOf(listOf("2.1")) == Owner.REMOVED && !ledger.areDeletionsParked(listOf(2))
                }
                isDeletionWaiting.countDown()
                assertTrue(isLedgerLocked.await(WAIT_MS, TimeUnit.MILLISECONDS))
                lldb.communicator.resume()
            }
        }
        val writing = CompletableFuture.runAsync { lldb.communicator.removeBreakpointById(OTHER_ID) }
        assertTrue(isDeletionWaiting.await(WAIT_MS, TimeUnit.MILLISECONDS))
        whileLedgerIsLocked {
            isLedgerLocked.countDown()
            eventually("the deletion was refused") { deleting.stackTrace.any { it.methodName == "parkDeletion" } }
            stopProgram()
            applyParkedDeletions()
        }
        writing.get(WAIT_MS, TimeUnit.MILLISECONDS)
        deleting.join(WAIT_MS)
        assertFalse(deleting.isAlive)
        assertFalse(lldb.communicator.isRunning)
    }

    /** Runs [action] with the lock of the [ledger], which asks for the size of the list while it holds it. */
    private fun whileLedgerIsLocked(action: () -> Unit) {
        val ids = object : AbstractList<Int>() {
            override val size: Int get() = 0.also { action() }
            override fun get(index: Int): Int = error("empty")
        }
        assertFalse(ledger.areDeletionsParked(ids))
    }

    private fun deletedIds(): Set<Int> =
        lldb.commands.filter { it.startsWith("breakpoint delete ") }.map { it.substringAfterLast(' ').toInt() }.toSet()

    private fun watBreakpoints() =
        GdbstubWasmMaterializer("wasmtime", lldb.communicator, ledger, changeOnlyWhenStopped = true, replyTimeoutMs = { WAIT_MS })

    /** At the instruction of the line breakpoint. */
    private val watBreakpoint = BinaryBreakpoint(
        id = "wat",
        identity = BinaryIdentity(contentSha256 = "aabb", elfBuildId = null),
        anchor = BinaryAnchor.Wasm(funcIdx = 0, byteOffset = 0x3d, funcName = null, instrOrdinal = 3),
        enabled = true,
        rehomed = false,
        stale = false,
        filePath = null,
    )

    private companion object {
        val A = "/src/a.rs" to 3
        const val SET_A = "breakpoint set --file \"a.rs\" --line 3"

        /** Not a breakpoint of these tests. */
        const val OTHER_ID = 99
        const val REFUSED = "error: no memory at this address"

        fun address(offset: Int) = "breakpoint set --address 0x40000000" + offset.toString(16).padStart(8, '0')
    }
}
