package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.messages.SimpleMessageBusConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.jetbrains.hexana.HexanaFileEditor
import org.jetbrains.hexana.HexanaFileEditorProvider
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.ui.WASM_FUNCTION_NAV_TARGET_KEY
import org.jetbrains.hexana.ui.WasmFunctionNavTarget

/**
 * Observes [BreakpointMaterializationCoordinator.executionPosition] and drives
 * [HexanaFileEditor.executionOffsetFlow] on every matching open editor so the
 * gutter can highlight the current instruction.
 *
 * "Matching" means the editor's [HexanaFileEditor.cachedIdentity] equals the
 * position's identity. All matching editors are updated; in practice there is at
 * most one (you can't open the same binary twice with different identities).
 */
@Service(Service.Level.PROJECT)
final class BinaryExecutionNavigator(private val project: Project) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val coordinator = project.getService(BreakpointMaterializationCoordinator::class.java)

    /** Held while an editor gets the current position, so that an older position never overwrites a newer one. */
    private val applyLock = Any()

    /** Waits for the platform to open the source file of the last [reveal]. EDT only. */
    private var sourceWatch: SimpleMessageBusConnection? = null

    init {
        coordinator.executionPosition
            .onEach { FileEditorManager.getInstance(project).allEditors.filterIsInstance<HexanaFileEditor>().forEach(::applyPositionTo) }
            .launchIn(scope)
    }

    /** Gives [editor] the current position if it shows that binary. An editor calls this once it knows its identity. */
    fun applyPositionTo(editor: HexanaFileEditor) {
        synchronized(applyLock) {
            val position = coordinator.executionPosition.value
            if (position == null) {
                editor.executionOffsetFlow.value = null
                return
            }
            if (!isShownBy(editor, position)) return
            editor.executionOffsetFlow.value = when (val anchor = position.anchor) {
                is BinaryAnchor.Wasm -> anchor.byteOffset
                is BinaryAnchor.Native -> anchor.virtualAddress.toLong()
            }
        }
    }

    /**
     * Shows the wasm instruction at [position] in "WAT (virtualized)", without moving the focus. Does nothing if the
     * program is no longer there. Call on the EDT.
     *
     * @param executedFile opened if no open editor shows the binary.
     * @param sourceFile the source of the stop, if known. The platform opens it for the same stop, maybe later, so the
     * module is brought back to the front once if that happens.
     */
    fun reveal(position: BinaryExecutionPosition, executedFile: VirtualFile?, sourceFile: VirtualFile?) {
        val anchor = position.anchor as? BinaryAnchor.Wasm ?: return
        if (coordinator.executionPosition.value != position) return
        val editors = FileEditorManager.getInstance(project).allEditors.filterIsInstance<HexanaFileEditor>()
        val file = editors.firstOrNull { isShownBy(it, position) }?.myFile ?: executedFile ?: return
        val target = WasmFunctionNavTarget(anchor.funcIdx, anchor.byteOffset)
        val editorsOfFile = editors.filter { it.myFile == file }
        if (editorsOfFile.isEmpty()) {
            file.putUserData(WASM_FUNCTION_NAV_TARGET_KEY, target)
        } else {
            editorsOfFile.forEach { it.requestWasmFunctionNav(target) }
        }

        sourceWatch?.disconnect()
        sourceWatch = if (sourceFile == null || sourceFile == file) null else returnFromSource(position, file, sourceFile)
        select(file)
    }

    private fun returnFromSource(
        position: BinaryExecutionPosition,
        file: VirtualFile,
        sourceFile: VirtualFile,
    ): SimpleMessageBusConnection {
        val connection = project.messageBus.simpleConnect()
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) {
                if (event.newFile != sourceFile) return
                connection.disconnect()
                ApplicationManager.getApplication().invokeLater(
                    { if (coordinator.executionPosition.value == position) select(file) },
                    project.disposed,
                )
            }
        })
        scope.launch {
            delay(SOURCE_WATCH_MS)
            connection.disconnect()
        }
        return connection
    }

    private fun select(file: VirtualFile) {
        val manager = FileEditorManager.getInstance(project)
        manager.openFile(file, false, true)
        manager.setSelectedEditor(file, HexanaFileEditorProvider.EDITOR_TYPE_ID)
    }

    private fun isShownBy(editor: HexanaFileEditor, position: BinaryExecutionPosition): Boolean =
        editor.cachedIdentity?.let(position.identity::matches) == true

    fun dispose() {
        scope.cancel()
    }

    private companion object {
        /** The platform opens the source file right after the stop. A later selection is the user's. */
        const val SOURCE_WATCH_MS = 2_000L
    }
}
