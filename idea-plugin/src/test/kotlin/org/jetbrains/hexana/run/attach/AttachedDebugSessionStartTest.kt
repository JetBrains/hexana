package org.jetbrains.hexana.run.attach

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

/**
 * An attached session has no run configuration, so it starts without an
 * ExecutionEnvironment. The session builder rejects that unless the tab is
 * requested explicitly ("Environment must be provided when showTab is false"),
 * which left the Attach to Process dialog's Attach button doing nothing.
 */
class AttachedDebugSessionStartTest : BasePlatformTestCase() {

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
     * created asynchronously; release them right before the light fixture's
     * leaked-editor check, after the queued UI work has run.
     */
    override fun tearDown() {
        try {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            EditorFactory.getInstance().allEditors.forEach { EditorFactory.getInstance().releaseEditor(it) }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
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
}
