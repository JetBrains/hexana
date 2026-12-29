package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import org.jetbrains.hexana.HexanaFileEditor
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryIdentity
import org.jetbrains.hexana.ui.WASM_FUNCTION_NAV_TARGET_KEY
import java.nio.file.Files
import java.nio.file.Path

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

        // Only once: from now on the user decides.
        manager!!.openFile(source, false)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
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

    private fun waitFor(what: String, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching("not in time: $what", condition, 10)
}
