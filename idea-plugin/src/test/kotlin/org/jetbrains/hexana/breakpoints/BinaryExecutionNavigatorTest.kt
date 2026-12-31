package org.jetbrains.hexana.breakpoints

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import org.jetbrains.hexana.HexanaFileEditor
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.ui.WASM_FUNCTION_NAV_TARGET_KEY
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JLabel

/** A stop at a breakpoint of the WAT view brings the module to the front and marks the stopped instruction. */
class BinaryExecutionNavigatorTest : FileEditorManagerTestCase() {

    private lateinit var dir: Path
    private lateinit var module: VirtualFile
    private lateinit var source: VirtualFile
    private lateinit var identity: BinaryIdentity
    private val coordinator get() = project.service<BreakpointMaterializationCoordinator>()
    private val navigator get() = project.service<BinaryExecutionNavigator>()

    override fun setUp() {
        super.setUp()
        dir = FileUtil.createTempDirectory("hexana", "reveal").toPath().toRealPath()
        module = write("module.wasm", byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        source = write("source.txt", "source".toByteArray())
        identity = BinaryIdentityProvider.identityFor(module)!!
    }

    override fun tearDown() {
        try {
            coordinator.executionResumed()
            manager!!.closeAllFiles()
            dir.toFile().deleteRecursively()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testStop_opensTheModuleAndMarksTheInstruction() {
        val position = stopAt(0x38)
        navigator.reveal(position, module, sourceFile = null)

        assertEquals(listOf(module), manager!!.selectedFiles.toList())
        assertNull("the editor took the target", module.getUserData(WASM_FUNCTION_NAV_TARGET_KEY))
        // The editor learns its identity after the stop.
        waitFor("the mark") { editor().executionOffsetFlow.value == 0x38L }
    }

    fun testStop_selectsTheOpenModule() {
        manager!!.openFile(module, false)
        manager!!.openFile(source, false)
        waitFor("the identity") { editor().cachedIdentity != null }
        val opened = editor()

        navigator.reveal(stopAt(0x38), executedFile = null, sourceFile = null)
        assertEquals(listOf(module), manager!!.selectedFiles.toList())
        assertSame(opened, editor())
    }

    /** The platform opens the source of the stop, which would hide the module. */
    fun testSourceOpenedForTheStop_doesNotHideTheModule() {
        navigator.reveal(stopAt(0x38), module, source)
        manager!!.openFile(source, false)
        waitFor("the module in front") { manager!!.selectedFiles.toList() == listOf(module) }
    }

    /** As in the IDE, where the second request comes some 50 ms after the first and used to undo the return. */
    fun testSourceOpenedTwiceForTheStop_doesNotHideTheModule() {
        // The first editor of a test run takes seconds to open, much longer than the time between the requests.
        manager!!.openFile(source, false)
        manager!!.openFile(module, false)
        dispatchEventsFor(100)

        navigator.reveal(stopAt(0x38), module, source)
        manager!!.openFile(source, false)
        dispatchEventsFor(50)
        manager!!.openFile(source, false)
        waitFor("the module in front") { manager!!.selectedFiles.toList() == listOf(module) }
        dispatchEventsFor(500)
        assertEquals(listOf(module), manager!!.selectedFiles.toList())
    }

    /** The source was in front before the stop, and the platform selects it again before anybody hears of the module. */
    fun testSourceThatWasInFront_doesNotHideTheModule() {
        manager!!.openFile(source, false)
        dispatchEventsFor(100)
        navigator.reveal(stopAt(0x38), module, source)
        manager!!.openFile(source, false)
        waitFor("the module in front") { manager!!.selectedFiles.toList() == listOf(module) }
        dispatchEventsFor(500)
        assertEquals(listOf(module), manager!!.selectedFiles.toList())
    }

    fun testUserWhoGoesToAnotherFileRightAfterTheStop_staysThere() {
        val other = write("other.txt", "other".toByteArray())
        navigator.reveal(stopAt(0x38), module, source)
        manager!!.openFile(source, false)
        dispatchEventsFor(50)
        manager!!.openFile(other, false)
        dispatchEventsFor(1_000)
        assertEquals(listOf(other), manager!!.selectedFiles.toList())
    }

    /** A slow IDE opens the source seconds after the stop. */
    fun testSourceOpenedLate_doesNotHideTheModule() {
        navigator.reveal(stopAt(0x38), module, source)
        dispatchEventsFor(2_600)
        assertEquals(listOf(module), manager!!.selectedFiles.toList())
        manager!!.openFile(source, false)
        assertModuleComesBackAndStays()
    }

    /** The UI thread is blocked right after the stop, and the source is opened as soon as it is free. */
    fun testSourceOpenedAfterAFreeze_doesNotHideTheModule() {
        manager!!.openFile(source, false)
        dispatchEventsFor(100)
        navigator.reveal(stopAt(0x38), module, source)
        Thread.sleep(2_600)
        manager!!.openFile(source, false)
        assertModuleComesBackAndStays()
    }

    /** The platform opens the source for the pause and again for the selected frame, which a slow debugger reports later. */
    fun testSourceOpenedAgainAfterTheReturn_doesNotHideTheModule() {
        navigator.reveal(stopAt(0x38), module, source)
        repeat(2) {
            manager!!.openFile(source, false)
            assertModuleComesBackAndStays()
        }
    }

    fun testSourceSelectedByTheUserWithTheMouse_staysInFront() = checkSourceSelectedByTheUser {
        IdeEventQueue.getInstance().dispatchEvent(
            MouseEvent(JLabel(), MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 1, 1, 1, false, MouseEvent.BUTTON1),
        )
    }

    fun testSourceSelectedByTheUserWithTheKeyboard_staysInFront() = checkSourceSelectedByTheUser {
        IdeEventQueue.getInstance().dispatchEvent(
            KeyEvent(JLabel(), KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED),
        )
    }

    /** The menu bar of macOS sends no mouse or key event to the IDE. */
    fun testSourceSelectedByTheUserWithAnAction_staysInFront() = checkSourceSelectedByTheUser {
        val action = object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) = Unit
        }
        ActionUtil.performAction(action, TestActionEvent.createTestEvent(action))
    }

    private fun checkSourceSelectedByTheUser(input: () -> Unit) {
        navigator.reveal(stopAt(0x38), module, source)
        manager!!.openFile(source, false)
        assertModuleComesBackAndStays()

        input()
        manager!!.openFile(source, false)
        dispatchEventsFor(1_500)
        assertEquals(listOf(source), manager!!.selectedFiles.toList())
    }

    /** The WAT breakpoint is removed, and a source breakpoint at the same instruction stops the program there again. */
    fun testNextStopAtTheSameInstruction_keepsTheSourceInFront() {
        navigator.reveal(stopAt(0x38), module, source)
        manager!!.openFile(source, false)
        assertModuleComesBackAndStays()

        coordinator.executionResumed()
        stopAt(0x38)
        manager!!.openFile(source, false)
        dispatchEventsFor(1_500)
        assertEquals(listOf(source), manager!!.selectedFiles.toList())
    }

    fun testSourceOpenedAfterResume_staysInFront() {
        navigator.reveal(stopAt(0x38), module, source)
        coordinator.executionResumed()
        manager!!.openFile(source, false)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(listOf(source), manager!!.selectedFiles.toList())
    }

    fun testProgramThatMovedOn_isNotShown() {
        val old = stopAt(0x38)
        stopAt(0x40)
        navigator.reveal(old, module, sourceFile = null)
        coordinator.executionResumed()
        navigator.reveal(old, module, sourceFile = null)
        assertEmpty(manager!!.openFiles)
        assertNull(module.getUserData(WASM_FUNCTION_NAV_TARGET_KEY))
    }

    private fun stopAt(offset: Long): BinaryExecutionPosition {
        val anchor = BinaryAnchor.Wasm(funcIdx = -1, byteOffset = offset, funcName = null, instrOrdinal = -1)
        return BinaryExecutionPosition(identity, anchor).also(coordinator::breakpointHit)
    }

    private fun editor(): HexanaFileEditor = manager!!.getAllEditors(module).filterIsInstance<HexanaFileEditor>().single()

    private fun write(name: String, bytes: ByteArray): VirtualFile {
        val path = Files.write(dir.resolve(name), bytes)
        return runWriteAction { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) } ?: error("no VFS file for $path")
    }

    private fun assertModuleComesBackAndStays() {
        waitFor("the module in front") { manager!!.selectedFiles.toList() == listOf(module) }
        dispatchEventsFor(1_000)
        assertEquals(listOf(module), manager!!.selectedFiles.toList())
    }

    private fun dispatchEventsFor(millis: Long) {
        val end = System.nanoTime() + millis * 1_000_000
        waitFor("$millis ms") { System.nanoTime() >= end }
    }

    private fun waitFor(what: String, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching("not in time: $what", condition, 30)
}
