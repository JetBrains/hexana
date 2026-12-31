package org.jetbrains.hexana.breakpoints

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.hexana.HexanaFileEditor
import org.jetbrains.hexana.HexanaFileEditorProvider
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.ui.WASM_FUNCTION_NAV_TARGET_KEY
import org.jetbrains.hexana.ui.WasmFunctionNavTarget
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent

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
final class BinaryExecutionNavigator(private val project: Project) : Disposable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val coordinator = project.getService(BreakpointMaterializationCoordinator::class.java)

    /** Held while an editor gets the current position, so that an older position never overwrites a newer one. */
    private val applyLock = Any()

    /** Brings the module of the last [reveal] back when the platform opens the source file. EDT only. */
    private var sourceWatch: Job? = null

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
     * @param sourceFile the source of the stop, if known. The platform opens it for the same stop, maybe much later and more
     * than once. The module is brought back each time, until the program goes on or the user does something.
     */
    fun reveal(position: BinaryExecutionPosition, executedFile: VirtualFile?, sourceFile: VirtualFile?) {
        val anchor = position.anchor as? BinaryAnchor.Wasm ?: return
        if (coordinator.executionPosition.value != position) return
        val editors = FileEditorManager.getInstance(project).allEditors.filterIsInstance<HexanaFileEditor>()
        val file = editors.firstOrNull { isShownBy(it, position) }?.myFile ?: executedFile ?: return
        val target = WasmFunctionNavTarget(anchor.funcIdx, anchor.byteOffset)

        sourceWatch?.cancel()
        sourceWatch = if (sourceFile == null || sourceFile == file) null else returnFromSource(position, file, target, sourceFile)
        show(file, target)
    }

    /**
     * The platform opens the source file in coroutines of its own, one for the pause and one for each selected frame. Nothing
     * tells when the last one is done, and a busy EDT delays them without a limit. So the watch has no time limit. It ends when
     * the program leaves [position], or at the first input of the user: from then on the source can be the user's choice.
     */
    private fun returnFromSource(
        position: BinaryExecutionPosition,
        file: VirtualFile,
        target: WasmFunctionNavTarget,
        sourceFile: VirtualFile,
    ): Job {
        val selections = Channel<Unit>(Channel.CONFLATED)
        val watch = scope.launch {
            val returning = launch { keepInFront(position, file, target, sourceFile, selections) }
            // Not equal but the same: the next stop can be at an equal position.
            coordinator.executionPosition.first { it !== position }
            returning.cancel()
        }

        val listeners = Disposer.newDisposable(this, "Hexana source watch")
        project.messageBus.connect(listeners).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (event.newFile == sourceFile) selections.trySend(Unit)
                }
            },
        )
        onUserInput(listeners) {
            // With the source in front already, the input cannot be the one that selects it.
            if (!isHiddenBySource(file, sourceFile)) watch.cancel()
        }
        watch.invokeOnCompletion { Disposer.dispose(listeners) }
        return watch
    }

    /**
     * Looks at the front tab each time the tabs were quiet for [SOURCE_QUIET_MS], and acts if two looks in a row agree, because a
     * busy EDT can use up the quiet time before the source is opened. It waits for a selection event only after the module stayed
     * in front: the platform sends the events later, and "the module and at once the source again" gives none.
     */
    private suspend fun keepInFront(
        position: BinaryExecutionPosition,
        file: VirtualFile,
        target: WasmFunctionNavTarget,
        sourceFile: VirtualFile,
        selections: Channel<Unit>,
    ) {
        var wasHidden: Boolean? = null
        while (true) {
            if (withTimeoutOrNull(SOURCE_QUIET_MS) { selections.receive() } != null) {
                wasHidden = null
                continue
            }
            val isHidden = withContext(Dispatchers.EDT) {
                if (coordinator.executionPosition.value !== position || !file.isValid) return@withContext null
                isHiddenBySource(file, sourceFile).also { if (it && wasHidden == true) show(file, target) }
            } ?: return
            if (isHidden != wasHidden) {
                wasHidden = isHidden
                continue
            }
            if (!isHidden) selections.receive()
            wasHidden = null
        }
    }

    /** False also if a split shows both. */
    private fun isHiddenBySource(file: VirtualFile, sourceFile: VirtualFile): Boolean {
        val front = FileEditorManager.getInstance(project).selectedFiles
        return sourceFile in front && file !in front
    }

    /** Calls [action] on the EDT before a mouse press, a key press or an action takes effect. The macOS menu bar sends only the last. */
    private fun onUserInput(parent: Disposable, action: () -> Unit) {
        val dispatcher = IdeEventQueue.EventDispatcher { event ->
            if (event.id == MouseEvent.MOUSE_PRESSED || event.id == KeyEvent.KEY_PRESSED) action()
            false
        }
        // The replacement, NonLockedEventDispatcher, does not exist in 2025.2.
        @Suppress("DEPRECATION")
        IdeEventQueue.getInstance().addDispatcher(dispatcher, parent)
        ApplicationManager.getApplication().messageBus.connect(parent).subscribe(
            AnActionListener.TOPIC,
            object : AnActionListener {
                override fun beforeActionPerformed(performed: AnAction, event: AnActionEvent) = action()
            },
        )
    }

    private fun show(file: VirtualFile, target: WasmFunctionNavTarget) {
        val manager = FileEditorManager.getInstance(project)
        val editors = manager.getAllEditors(file).filterIsInstance<HexanaFileEditor>()
        if (editors.isEmpty()) {
            file.putUserData(WASM_FUNCTION_NAV_TARGET_KEY, target)
        } else {
            editors.forEach { it.requestWasmFunctionNav(target) }
        }
        manager.openFile(file, false, true)
        manager.setSelectedEditor(file, HexanaFileEditorProvider.EDITOR_TYPE_ID)
    }

    private fun isShownBy(editor: HexanaFileEditor, position: BinaryExecutionPosition): Boolean =
        editor.cachedIdentity?.let(position.identity::matches) == true

    override fun dispose() {
        scope.cancel()
    }

    private companion object {
        /** The platform opens the source file twice for one stop, up to 280 ms apart on an idle machine. A return in between flickers. */
        const val SOURCE_QUIET_MS = 300L
    }
}
