package org.jetbrains.hexana.run

import com.intellij.testFramework.UsefulTestCase
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal const val TIMED_OUT_MESSAGE =
    "Breakpoints were not ready within 10 seconds. The program was started anyway, so some breakpoints may be missed."

/** The program is resumed after every breakpoint is confirmed, or after one common limit with exactly one message. */
class GdbstubStartSequenceTest : UsefulTestCase() {

    private val steps = FakeSteps()

    // ---- LLDB answers ----

    fun testEverythingAnswered_resumesLast_withoutAMessage() {
        steps.lineBreakpoints = listOf(100, 100)
        steps.binaryBreakpoints = listOf(100)
        steps.firstStopCheck = 100
        assertEquals(GdbstubStartResult.DONE, runSequence())
        assertEquals(
            listOf("line 0", "line 1", "binary 0", "prepare", "first stop", "event loop", "resume"),
            steps.events,
        )
        assertEmpty(steps.warnings)
    }

    fun testUserStopAtTheStart_isPresentedInsteadOfResumed() {
        steps.firstStopIsOurs = true
        assertEquals(GdbstubStartResult.DONE, runSequence())
        assertEquals(listOf("prepare", "first stop", "event loop", "present"), steps.events)
        assertEmpty(steps.warnings)
    }

    // ---- LLDB does not answer ----

    fun testUnansweredLineBreakpoint() {
        steps.lineBreakpoints = listOf(100, null, 100)
        steps.binaryBreakpoints = listOf(100)
        assertTimedOut()
        assertEquals(
            "the rest is still written before the program starts, and the first stop is not checked",
            listOf("line 0", "line 1", "line 2", "binary 0", "event loop", "resume"),
            steps.events - "prepare",
        )
    }

    fun testThreeUnansweredLineBreakpoints_shareOneLimit() {
        steps.lineBreakpoints = listOf(null, null, null)
        assertTimedOut()
    }

    fun testSlowAnswers_shareOneLimit() {
        steps.lineBreakpoints = listOf(4_000, 4_000, 4_000)
        assertTimedOut()
    }

    fun testUnansweredAddressBreakpoint() {
        steps.lineBreakpoints = listOf(100)
        steps.binaryBreakpoints = listOf(null)
        assertTimedOut()
        assertDoesntContain(steps.events, "first stop")
    }

    fun testUnansweredFirstStopCheck() {
        steps.lineBreakpoints = listOf(100)
        steps.firstStopCheck = null
        assertTimedOut()
        assertContainsElements(steps.events, "first stop")
    }

    /** The coordinator may finish its push although a question got no answer, and the other way round. */
    fun testBinarySessionThatTimedOut_countsWithoutAnUnansweredQuestion() {
        steps.binaryResult = CompletableFuture.completedFuture(GdbstubStartResult.TIMED_OUT)
        assertEquals(GdbstubStartResult.TIMED_OUT, runSequence())
        assertEquals(listOf(TIMED_OUT_MESSAGE), steps.warnings)
        assertEquals("resume", steps.events.last())
    }

    fun testBinarySessionThatNeverFinishes_endsAtTheLimit() {
        steps.binaryResult = CompletableFuture()
        val limitMs = 300L
        val start = System.nanoTime()
        val sequence = GdbstubStartSequence(steps, limitMs)
        val result = CompletableFuture.supplyAsync { sequence.run() }.get(ScriptedLldb.WAIT_MS, TimeUnit.MILLISECONDS)
        val tookMs = (System.nanoTime() - start) / 1_000_000
        assertEquals(GdbstubStartResult.TIMED_OUT, result)
        assertTrue("took $tookMs ms", tookMs in limitMs - 5..limitMs + 2_000)
        assertEquals(listOf(TIMED_OUT_MESSAGE), steps.warnings)
        assertEquals("resume", steps.events.last())
    }

    // ---- Lines that LLDB cannot find are searched in the module ----

    /** The program is stopped and no question is open, so the search costs the questions nothing. */
    fun testSlowSearch_takesNoTimeFromTheQuestions() {
        fun leftMs(searchMs: Long): Map<String, Long> {
            val steps = FakeSteps()
            steps.lineBreakpoints = listOf(4_000)
            steps.searchMs = searchMs
            steps.missingLines = listOf(3_000)
            steps.binaryBreakpoints = listOf(2_000)
            steps.firstStopCheck = 900
            assertEquals(GdbstubStartResult.DONE, runSequence(steps))
            assertEquals(
                listOf("line 0", "search", "missing line 0", "binary 0", "prepare", "first stop", "event loop", "resume"),
                steps.events,
            )
            assertEmpty(steps.warnings)
            return steps.leftMs
        }
        assertEquals(mapOf("line 0" to 10_000L, "missing line 0" to 6_000L, "binary 0" to 3_000L, "first stop" to 1_000L), leftMs(30_000))
        assertEquals("as without a search", leftMs(1), leftMs(30_000))
    }

    fun testSilentLldbAfterASlowSearch_stillWarnsOnce() {
        steps.lineBreakpoints = listOf(100)
        steps.searchMs = 30_000
        steps.missingLines = listOf(null)
        steps.binaryBreakpoints = listOf(100)
        assertEquals(GdbstubStartResult.TIMED_OUT, runSequence())
        assertEquals(listOf(TIMED_OUT_MESSAGE), steps.warnings)
        assertEquals(listOf("event loop", "resume"), steps.events.takeLast(2))
        assertEquals("only the search is not counted", LIMIT_MS + 30_000, steps.nowMs)
    }

    fun testSearchThatFails_stillResumesWithoutAWarning() {
        steps.searchMs = 30_000
        steps.binaryBreakpoints = listOf(100)
        steps.failAt = "search"
        assertEquals(GdbstubStartResult.DONE, runSequence())
        assertContainsElements(steps.events, "search")
        assertEquals(LIMIT_MS, steps.leftMs["binary 0"])
        assertEmpty(steps.warnings)
        assertEquals("resume", steps.events.last())
    }

    fun testSessionStoppedDuringTheSearch_sendsNothingMore() {
        for ((step, expected) in mapOf(
            "search" to listOf("line 0", "search", "end session"),
            "missing line 0" to listOf("line 0", "search", "missing line 0", "end session"),
        )) {
            val steps = FakeSteps()
            steps.lineBreakpoints = listOf(100)
            steps.searchMs = 30_000
            steps.missingLines = listOf(100)
            steps.binaryBreakpoints = listOf(100)
            steps.stopSessionAt = step
            runSequence(steps)
            assertEquals(expected, steps.events)
            assertEmpty(steps.warnings)
        }
    }

    // ---- No breakpoint session ----

    fun testUnreadableModule_warnsOnlyIfAWatBreakpointIsEnabled() {
        for (enabled in listOf(true, false)) {
            val steps = FakeSteps()
            steps.binaryResult = CompletableFuture.completedFuture(GdbstubStartResult.UNAVAILABLE)
            steps.hasEnabledBinaryBreakpoint = enabled
            assertEquals(GdbstubStartResult.UNAVAILABLE, runSequence(steps))
            assertEquals(if (enabled) listOf(UNAVAILABLE_MESSAGE) else emptyList(), steps.warnings)
            assertEquals("resume", steps.events.last())
            assertTrue("does not wait for the limit", steps.nowMs < LIMIT_MS)
        }
    }

    fun testTimeoutAndUnreadableModule_giveOneMessage() {
        steps.lineBreakpoints = listOf(null)
        steps.hasEnabledBinaryBreakpoint = true
        steps.binaryResult = CompletableFuture.completedFuture(GdbstubStartResult.UNAVAILABLE)
        assertTimedOut()
    }

    fun testBinarySessionThatFails_endsTheWait() {
        steps.hasEnabledBinaryBreakpoint = true
        steps.binaryResult = CompletableFuture.failedFuture(IllegalStateException("cannot hash the module"))
        assertEquals(GdbstubStartResult.UNAVAILABLE, runSequence())
        assertEquals(listOf(UNAVAILABLE_MESSAGE), steps.warnings)
        assertEquals("resume", steps.events.last())
    }

    fun testExceptionInAStep_stillResumes() {
        for (step in listOf("line 0", "binary 0", "prepare", "first stop")) {
            val steps = FakeSteps()
            steps.lineBreakpoints = listOf(100)
            steps.binaryBreakpoints = listOf(100)
            steps.failAt = step
            runSequence(steps)
            assertEquals(step, listOf("event loop", "resume"), steps.events.takeLast(2))
        }
    }

    // ---- The program or LLDB ends ----

    /** Nothing was started, so there is nothing to warn about. The event loop ends the session. */
    fun testProgramThatEndsDuringTheStart_isNeitherResumedNorWarnedAbout() {
        for (step in listOf("line 0", "binary 0", "first stop")) {
            val steps = FakeSteps()
            steps.lineBreakpoints = listOf(100)
            steps.binaryBreakpoints = listOf(100)
            steps.hasEnabledBinaryBreakpoint = true
            steps.endAt = step
            runSequence(steps)
            assertEquals(step, "event loop", steps.events.last())
            assertEmpty(steps.warnings)
        }
    }

    // ---- The user stops the session ----

    fun testSessionStoppedDuringAWait_isNotResumed() {
        for (step in listOf("line 0", "binary 0", "first stop")) {
            val steps = FakeSteps()
            steps.lineBreakpoints = listOf(100)
            steps.binaryBreakpoints = listOf(100)
            steps.stopSessionAt = step
            runSequence(steps)
            assertDoesntContain(steps.events, "event loop", "resume", "present")
            assertContainsElements(steps.events, "end session")
        }
    }

    private fun assertTimedOut() {
        assertEquals(GdbstubStartResult.TIMED_OUT, runSequence())
        assertEquals(listOf(TIMED_OUT_MESSAGE), steps.warnings)
        assertEquals(listOf("event loop", "resume"), steps.events.takeLast(2))
        assertTrue("took ${steps.nowMs} ms", steps.nowMs <= LIMIT_MS)
    }

    private fun runSequence(steps: FakeSteps = this.steps): GdbstubStartResult = GdbstubStartSequence(steps, LIMIT_MS, steps::nowMs).run()

    /** Each question costs its time on a fake clock, or the time that is left if it is `null` (no answer). */
    private class FakeSteps : GdbstubStartSteps {
        var lineBreakpoints = listOf<Long?>()
        var searchMs = 0L
        var missingLines = listOf<Long?>()
        var binaryBreakpoints = listOf<Long?>()
        var firstStopCheck: Long? = 0
        var firstStopIsOurs = false
        var binaryResult: CompletableFuture<GdbstubStartResult> = CompletableFuture.completedFuture(GdbstubStartResult.DONE)
        var failAt: String? = null
        var stopSessionAt: String? = null
        var endAt: String? = null

        var nowMs = 0L
        val events = CopyOnWriteArrayList<String>()
        val warnings = CopyOnWriteArrayList<String>()

        /** How much time each question got. */
        val leftMs = LinkedHashMap<String, Long>()

        override var hasTimedOutQuestion = false
        override var hasEnabledBinaryBreakpoint = false
        override var isSessionStopped = false
        override var hasEnded = false

        override fun replayLineBreakpoints(timeLeftMs: () -> Long) =
            lineBreakpoints.forEachIndexed { index, costMs -> ask("line $index", costMs, timeLeftMs) }

        override fun findMissingLines() {
            if (searchMs == 0L) return
            nowMs += searchMs
            event("search")
        }

        override fun setMissingLines(timeLeftMs: () -> Long) =
            missingLines.forEachIndexed { index, costMs -> ask("missing line $index", costMs, timeLeftMs) }

        override fun startBinarySession(timeLeftMs: () -> Long): CompletableFuture<GdbstubStartResult> {
            binaryBreakpoints.forEachIndexed { index, costMs -> ask("binary $index", costMs, timeLeftMs) }
            return binaryResult
        }

        override fun beforeFirstStopCheck() = event("prepare")

        override fun checkFirstStop(timeLeftMs: () -> Long): (() -> Unit)? {
            ask("first stop", firstStopCheck, timeLeftMs)
            return if (firstStopIsOurs) ({ event("present") }) else null
        }

        override fun endBinarySession() = event("end session")

        override fun warn(message: String) {
            warnings += message
        }

        override fun startEventLoop() = event("event loop")

        override fun resume() = event("resume")

        private fun ask(name: String, costMs: Long?, timeLeftMs: () -> Long) {
            val leftMs = timeLeftMs()
            assertTrue("$name got $leftMs ms", leftMs in 0..LIMIT_MS)
            this.leftMs[name] = leftMs
            if (costMs == null || costMs > leftMs) {
                nowMs += leftMs
                hasTimedOutQuestion = true
            } else {
                nowMs += costMs
            }
            event(name)
        }

        private fun event(name: String) {
            events += name
            if (name == stopSessionAt) isSessionStopped = true
            if (name == endAt) {
                hasEnded = true
                // An unanswered question counts as timed out, also if nobody is left to answer it.
                hasTimedOutQuestion = true
            }
            if (name == failAt) error("failed at $name")
        }
    }

    private companion object {
        const val LIMIT_MS = 10_000L
        const val UNAVAILABLE_MESSAGE =
            "Breakpoints set in WAT (virtualized) are not active: the module file could not be read."
    }
}
