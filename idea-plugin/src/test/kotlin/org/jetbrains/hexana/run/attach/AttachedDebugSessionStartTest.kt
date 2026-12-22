package org.jetbrains.hexana.run.attach

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import org.jetbrains.hexana.run.startAttachedDebugSession
import org.jetbrains.hexana.run.withWriteIntentOnEdt
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * An attached session has no run configuration, so it starts without an
 * ExecutionEnvironment. The session builder rejects that unless the tab is
 * requested explicitly ("Environment must be provided when showTab is false"),
 * which left the Attach to Process dialog's Attach button doing nothing.
 */
class AttachedDebugSessionStartTest : BasePlatformTestCase() {

    /**
     * The attach dialog calls the debugger from a plain Swing event, without
     * the write-intent lock that modal progress requires before 2026.2.
     */
    fun testTakesTheWriteIntentLockOnAPlainSwingEvent() {
        val application = ApplicationManager.getApplication()
        val locks = CompletableFuture<Pair<Boolean, Boolean>>()
        SwingUtilities.invokeLater {
            try {
                val before = application.isWriteIntentLockAcquired
                locks.complete(before to withWriteIntentOnEdt { application.isWriteIntentLockAcquired })
            } catch (e: Throwable) {
                locks.completeExceptionally(e)
            }
        }
        PlatformTestUtil.waitWithEventsDispatching("the Swing event did not run", { locks.isDone }, 10)
        val (before, inside) = locks.get(1, TimeUnit.SECONDS)
        assertFalse("the event already had the lock, so this test proves nothing", before)
        assertTrue(inside)
    }

    fun testStartsASessionWithoutARunEnvironment() {
        var started: XDebugSession? = null
        startAttachedDebugSession(project, "node (42)", object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess {
                started = session
                return IdleDebugProcess(session)
            }
        })
        val session = started ?: error("the debug process starter was not called")
        try {
            assertEquals("node (42)", session.sessionName)
            assertTrue(XDebuggerManager.getInstance(project).debugSessions.contains(session))
        } finally {
            session.stop()
            @Suppress("DEPRECATION")
            Disposer.dispose(session.runContentDescriptor)
        }
    }

    /**
     * The session opened a Debug tab whose console and watch editors are
     * created asynchronously (the split debugger builds the tab in a
     * coroutine), sometimes after the session already stopped. One pass over
     * the event queue is not enough on a loaded CI agent, so keep dispatching
     * and releasing until no editor has appeared for [EDITORS_QUIET_MS], then
     * let the light fixture run its leaked-editor check.
     */
    override fun tearDown() {
        try {
            releaseEditorsUntilQuiet()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun releaseEditorsUntilQuiet() {
        val factory = EditorFactory.getInstance()
        val deadline = System.currentTimeMillis() + EDITORS_DEADLINE_MS
        var quietSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val editors = factory.allEditors
            if (editors.isNotEmpty()) {
                editors.forEach(factory::releaseEditor)
                quietSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - quietSince >= EDITORS_QUIET_MS) {
                return
            }
            Thread.sleep(20)
        }
    }

    private class IdleDebugProcess(session: XDebugSession) : XDebugProcess(session) {
        override fun stop() = Unit

        override fun getEditorsProvider(): XDebuggerEditorsProvider = object : XDebuggerEditorsProvider() {
            override fun getFileType(): FileType = PlainTextFileType.INSTANCE

            override fun createDocument(
                project: Project,
                text: String,
                sourcePosition: XSourcePosition?,
                mode: EvaluationMode,
            ): Document = EditorFactory.getInstance().createDocument(text)
        }
    }

    private companion object {
        const val EDITORS_QUIET_MS = 1_000L
        const val EDITORS_DEADLINE_MS = 15_000L
    }
}
