package org.jetbrains.hexana.run

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.breakpoints.BinaryBreakpointRegistry
import org.jetbrains.hexana.breakpoints.BinaryBreakpointRegistryState
import org.jetbrains.hexana.breakpoints.BreakpointMaterializationCoordinator
import org.jetbrains.hexana.breakpoints.GdbstubWasmMaterializer
import org.jetbrains.hexana.breakpoints.MaterializationSession
import org.jetbrains.hexana.run.ScriptedLldb.Companion.STOP_AT_1
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.shared.MaterializationState
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The start with its real parts: sequence, coordinator, materializer, ledger and communicator. Only the LLDB process is
 * scripted, and the limit is shortened.
 *
 * "One warning" means the message of the start sequence. The coordinator's own summary notification is not counted.
 */
class GdbstubStartSilentLldbTest : BasePlatformTestCase() {

    private val identity = BinaryIdentity(contentSha256 = "start-sequence-test", elfBuildId = null)
    private val coordinator get() = project.service<BreakpointMaterializationCoordinator>()
    private val registry get() = BinaryBreakpointRegistry.getInstance(project)

    private lateinit var lldb: ScriptedLldb
    private val ledger = GdbstubBreakpointLedger()
    private val warnings = CopyOnWriteArrayList<String>()

    override fun setUp() {
        super.setUp()
        registry.loadState(BinaryBreakpointRegistryState())
        lldb = ScriptedLldb()
    }

    override fun tearDown() {
        try {
            coordinator.sessionEnded(SESSION_ID)
            eventually("the session is over") { coordinator.states.value.isEmpty() }
            registry.loadState(BinaryBreakpointRegistryState())
            lldb.close()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    // ---- LLDB never answers ----

    fun testSilentLldb_withOneWatBreakpoint() {
        lldb.answersEndMarkers = false
        addWatBreakpoint()
        assertStartsAtTheLimit(setBreakpoint = SET_ADDRESS)
    }

    fun testSilentLldb_withOneLineBreakpoint() {
        lldb.answersEndMarkers = false
        assertStartsAtTheLimit(setBreakpoint = SET_LINE, lines = listOf("main.rs"))
    }

    // ---- LLDB answers ----

    fun testLldbAnswersAll_continueFollowsTheLastAnswer() {
        val bp = addWatBreakpoint()
        val lastAnswerNanos = AtomicLong()
        answerInOrder {
            Thread.sleep(50)
            lastAnswerNanos.set(System.nanoTime())
        }
        assertEquals(GdbstubStartResult.DONE, start(limitMs = 10_000, lines = listOf("main.rs")).result)

        assertEmpty(warnings)
        assertEquals(listOf(SET_LINE, SET_ADDRESS), lldb.breakpointCommands)
        assertEquals("continue", lldb.commands.last())
        assertTrue(lldb.writtenAtNanos("continue") > lastAnswerNanos.get())
        assertEquals(MaterializationState.VERIFIED, coordinator.states.value[bp]?.state)
    }

    /** The LLDB of the wasi-sdk has no Python. */
    fun testLldbWithoutPython_setsBothKindsBeforeTheStart() {
        lldb.close()
        lldb = ScriptedLldb(hasPython = false)
        lldb.onCommand = PlainLldbBreakpoints(lldb)::run
        val bp = addWatBreakpoint()
        assertEquals(GdbstubStartResult.DONE, start(limitMs = 10_000, lines = listOf("main.rs")).result)

        assertEmpty(warnings)
        assertEquals(listOf(SET_LINE, SET_ADDRESS), lldb.breakpointCommands)
        assertEquals("continue", lldb.commands.last())
        assertEquals(MaterializationState.VERIFIED, coordinator.states.value[bp]?.state)
        assertEquals(GdbstubBreakpointLedger.Owner.LIVE, ledger.ownerOf(listOf("2.1")))
    }

    fun testLeftoversOfConnecting_doNotRejectTheBreakpoint() {
        val bp = addWatBreakpoint()
        lldb.stdout("Process 1 stopped\n* thread #1, stop reason = signal SIGTRAP\n    frame #0: 0x00000000 ")
        answerInOrder { lldb.stderr("error: memory read failed for 0x0") }
        assertEquals(GdbstubStartResult.DONE, start(limitMs = 10_000).result)

        assertEmpty(warnings)
        assertEquals(MaterializationState.VERIFIED, coordinator.states.value[bp]?.state)
        assertEquals("no breakpoint delete", listOf(SET_ADDRESS), lldb.breakpointCommands)
    }

    // ---- LLDB answers after the limit ----

    fun testLateAnswer_makesTheBreakpointVerified_andItsHitLive() = assertLateAnswerCounts(programOutput = null)

    fun testLateAnswer_afterProgramOutputThatLooksLikeAnError() = assertLateAnswerCounts(programOutput = "error: no more input")

    private fun assertLateAnswerCounts(programOutput: String?) {
        val bp = addWatBreakpoint()
        lldb.onCommand = {
            if (it == "continue") {
                programOutput?.let(lldb::stdout)
                lldb.answerBreakpoint(lldb.questions.first(), id = 1)
                lldb.stdout(STOP_AT_1)
            }
        }
        assertEquals(GdbstubStartResult.TIMED_OUT, start(limitMs = LIMIT_MS).result)
        assertEquals(listOf(TIMED_OUT_MESSAGE), warnings)

        val stop = lldb.communicator.waitForStopEvent(ScriptedLldb.WAIT_MS) as LldbCommunicator.StopEvent.BreakpointHit
        assertEquals(GdbstubBreakpointLedger.Owner.LIVE, ledger.ownerOf(stop.breakpointIds))
        eventually("the breakpoint is verified") { coordinator.states.value[bp]?.state == MaterializationState.VERIFIED }
        assertEquals("neither deleted nor set again", listOf(SET_ADDRESS), lldb.breakpointCommands)
    }

    private fun assertStartsAtTheLimit(setBreakpoint: String, lines: List<String> = emptyList()) {
        val start = start(LIMIT_MS, lines)
        assertEquals(GdbstubStartResult.TIMED_OUT, start.result)
        assertEquals(listOf(TIMED_OUT_MESSAGE), warnings)
        assertEquals("the first stop is not checked any more", listOf(setBreakpoint, "continue"), lldb.commands)
        val tookMs = (lldb.writtenAtNanos("continue") - start.startedAtNanos) / 1_000_000
        assertTrue("not before the limit, and no second wait: $tookMs ms", tookMs in LIMIT_MS - 10..LIMIT_MS * 2 - 100)
    }

    /** Numbers the breakpoints from 1. The first stop belongs to none of them. */
    private fun answerInOrder(beforeAnswer: () -> Unit) {
        var nextId = 1
        lldb.onQuestion = {
            beforeAnswer()
            if (it.kind == "breakpoint") lldb.answerBreakpoint(it, nextId++) else lldb.answerStopCheck(it)
        }
    }

    private fun addWatBreakpoint(): String =
        registry.add(identity, BinaryAnchor.Wasm(funcIdx = 2, byteOffset = 0x5C, funcName = "spin", instrOrdinal = 0), null).id

    private class Start(val result: GdbstubStartResult, val startedAtNanos: Long)

    private fun start(limitMs: Long, lines: List<String> = emptyList()): Start {
        val startedAtNanos = System.nanoTime()
        val sequence = GdbstubStartSequence(RealSteps(lines), limitMs)
        val result = ApplicationManager.getApplication().executeOnPooledThread(Callable { sequence.run() })
        return Start(result.get(20, TimeUnit.SECONDS), startedAtNanos)
    }

    /** What a debug process does in the steps. */
    private inner class RealSteps(private val lines: List<String>) : GdbstubStartSteps {
        private val lineBreakpoints = GdbstubLineBreakpoints<String>(ledger, lldb.communicator, changeOnlyWhenStopped = true)

        override val hasTimedOutQuestion get() = lldb.communicator.hasTimedOutQuestion
        override val hasEnabledBinaryBreakpoint get() = registry.breakpoints.value.any { it.enabled }
        override val isSessionStopped get() = false
        override val hasEnded get() = lldb.communicator.hasEnded

        override fun replayLineBreakpoints(timeLeftMs: () -> Long) =
            lines.forEach { lineBreakpoints.send(it, it, LINE, timeLeftMs()) }

        override fun startBinarySession(timeLeftMs: () -> Long): CompletableFuture<GdbstubStartResult> {
            val materializer = GdbstubWasmMaterializer(
                "wasmtime", lldb.communicator, ledger, changeOnlyWhenStopped = true, replyTimeoutMs = timeLeftMs,
            )
            val session = MaterializationSession(SESSION_ID, identity, launchedPath = null, materializer, rehomer = null)
            return CompletableFuture.supplyAsync {
                val finished = coordinator.sessionStartedAndAwaitInitialPush(session, timeLeftMs())
                if (finished) GdbstubStartResult.DONE else GdbstubStartResult.TIMED_OUT
            }
        }

        override fun beforeFirstStopCheck() = lldb.communicator.drainPendingStopEvents()

        override fun checkFirstStop(timeLeftMs: () -> Long): (() -> Unit)? {
            val stop = lineBreakpoints.checkFirstStop(timeLeftMs)
            return if (stop == GdbstubLineBreakpoints.FirstStop.None) null else ({ fail("presents $stop") })
        }

        override fun endBinarySession() = coordinator.sessionEnded(SESSION_ID)

        override fun warn(message: String) {
            warnings += message
        }

        override fun startEventLoop() = Unit

        override fun resume() = lldb.communicator.resume()
    }

    private companion object {
        const val SESSION_ID = "start-sequence-test"
        const val LIMIT_MS = 1_000L
        const val LINE = 7
        const val SET_ADDRESS = "breakpoint set --address 0x400000000000005c"
        const val SET_LINE = "breakpoint set --file \"main.rs\" --line $LINE"
    }
}
