package org.jetbrains.hexana.mcp.scripting

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.GenericBinaryProvider
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** The states of a session that cannot be asked any more, which the hosts have to handle. */
class HexanaScriptSessionClosedTest {

    @Test
    fun evalThatThrowsAfterDeclaring_listsTheSlicesButIsClosed() {
        open("throw new Error('boom');").use { session ->
            assertEquals(HexanaScriptStatus.SCRIPT_ERROR, session.initialResult.status)
            assertEquals(listOf("user:a", "user:b"), session.initialResult.slices.map { it.name })
            // Checks are not listed after a failed eval, so only tables can ask such a session.
            assertEquals(emptyList(), session.initialResult.checks)
            assertFalse(session.isAlive)
            assertFailsWith<HexanaScriptSessionClosedException> { session.fetchPage("user:a", 0, 10) }
        }
    }

    @Test
    fun rowsTimeout_closesTheSessionForLaterCalls() {
        open("").use { session ->
            val timedOut = session.fetchPage("user:b", 0, 10)
            assertEquals("TIMEOUT", (timedOut as SlicePageResult.Err).error.diagnostic.code)

            assertFailsWith<HexanaScriptSessionClosedException> { session.fetchPage("user:a", 0, 10) }
            assertFailsWith<HexanaScriptSessionClosedException> { session.runChecks() }
        }
    }

    /**
     * `user:a` returns no rows, `user:b` never returns.
     *
     * One limit covers the eval and each later call. When a slow machine cannot evaluate the script within it, the script
     * is opened again with twice as much, so the usual run waits for the short limit only.
     */
    private fun open(tail: String): HexanaScriptSession {
        var timeoutMillis = 5_000L
        while (true) {
            val session = openWithin(timeoutMillis, tail)
            if (session.initialResult.status != HexanaScriptStatus.TIMEOUT || timeoutMillis >= MAX_TIMEOUT_MILLIS) return session
            session.close()
            timeoutMillis *= 2
        }
    }

    private fun openWithin(timeoutMillis: Long, tail: String) =
        HexanaScriptRunner(limits = HexanaScriptLimits(timeoutMillis = timeoutMillis)).openSession(
            source = HexanaScriptSource.Inline(
                """
                const columns = [{ name: "id", type: "int" }];
                hexana.defineSlice({ name: "user:a", columns, rows: function() { return []; } });
                hexana.defineSlice({ name: "user:b", columns, rows: function() { while (true) {} } });
                hexana.defineCheck({ id: "user:c", severity: "error", run: function() { return []; } });
                $tail
                """,
            ),
            binaryProvider = GenericBinaryProvider(byteArrayOf(0).toCommonByteBuffer()),
        )

    private companion object {
        const val MAX_TIMEOUT_MILLIS = 40_000L
    }
}
