package org.jetbrains.hexana.ui.panel

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.mcp.scripting.HexanaScriptSessionClosedException
import org.jetbrains.hexana.shared.scripting.CheckFinding
import org.jetbrains.hexana.shared.scripting.CheckRegistrationInfo
import org.jetbrains.hexana.shared.scripting.CheckSeverity
import org.jetbrains.hexana.shared.scripting.SliceColumn
import org.jetbrains.hexana.shared.scripting.SliceColumnType
import org.jetbrains.hexana.shared.scripting.SliceRegistrationInfo
import java.util.concurrent.CancellationException

/** What a script tab does with a session that cannot be asked any more. */
class ScriptClosedSessionTest : UsefulTestCase() {
    private val slices = listOf(
        SliceRegistrationInfo("user:a", emptyList(), emptyList(), listOf(SliceColumn("id", SliceColumnType.STRING))),
    )
    private val checks = listOf(CheckRegistrationInfo("user:c", CheckSeverity.ERROR, description = null))

    /** A script that declares a table or a check and then throws: its error is in the legacy view. */
    fun testFailedEval_showsTheScriptOutput() {
        assertEquals(ScriptRenderMode.Legacy, renderModeFor(slices, emptyList(), sessionAlive = false))
        assertEquals(ScriptRenderMode.Legacy, renderModeFor(emptyList(), checks, sessionAlive = false))
        assertEquals(ScriptRenderMode.Compound, renderModeFor(slices, checks, sessionAlive = true))
    }

    fun testChecksOfAClosedSession_giveOneErrorFinding() {
        val finding = checkFindingsOf { throw HexanaScriptSessionClosedException() }.single()

        assertEquals(CheckSeverity.ERROR, finding.severity)
        assertTrue(finding.message, finding.message.startsWith("The script was stopped, "))
    }

    fun testChecksOfALiveSession_areReturnedAsTheyAre() {
        val findings = listOf(CheckFinding(checkId = "user:c", severity = CheckSeverity.ERROR, message = "m"))

        assertSame(findings, checkFindingsOf { findings })
    }

    fun testCancelledChecks_stayCancelled() {
        val cancelled = CancellationException("cancelled")

        try {
            checkFindingsOf { throw cancelled }
            fail("the cancellation was swallowed")
        } catch (e: CancellationException) {
            assertSame(cancelled, e)
        }
    }
}
