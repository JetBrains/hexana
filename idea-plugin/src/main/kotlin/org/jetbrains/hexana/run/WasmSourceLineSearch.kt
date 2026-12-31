package org.jetbrains.hexana.run

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.shared.SourceFileMatch
import org.jetbrains.hexana.shared.WasmLineLookup
import org.jetbrains.hexana.shared.WasmSourceLines
import org.jetbrains.hexana.shared.WasmSourcePosition
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What a debug session reads the line table of its module for. */
internal enum class LineTableUse { SEARCH, POSITION }

/**
 * The source lines of the module that a debug-server session runs. [module] is null if there is no module file.
 *
 * Large modules take seconds, so never call it on the EDT. [onUse] is called on the calling thread before each use.
 */
internal class WasmSourceLineSearch(
    private val project: Project,
    private val modulePath: String?,
    private val module: () -> CommonByteBuffer?,
    private val isSessionStopped: () -> Boolean,
    private val onUse: (LineTableUse) -> Unit,
) {
    val hasModule: Boolean get() = module() != null

    /** Guards [lines]. Never held while waiting for LLDB. */
    private val lock = ReentrantLock()
    private val lines: WasmSourceLines? by lazy(LazyThreadSafetyMode.NONE) { module()?.let(WasmSourceLines::create) }

    private val matcher by lazy {
        WasmSourceFileMatcher(modulePath.orEmpty(), project.basePath) { path ->
            LocalFileSystem.getInstance().refreshAndFindFileByPath(path)?.takeIf { !it.isDirectory }?.canonicalPath
        }
    }

    /** Looks up [line] (1-based) of the file at [path]. Returns null if the session was stopped. */
    fun find(path: String, line: Int): WasmLineLookup? {
        onUse(LineTableUse.SEARCH)
        val startedAt = System.nanoTime()
        val finished = CountDownLatch(1)
        val progress = AppExecutorUtil.getAppScheduledExecutorService()
            .schedule({ showProgressUntil(finished) }, PROGRESS_DELAY_MS, TimeUnit.MILLISECONDS)
        try {
            val lookup = lock.withLock { lines?.find(line, isSessionStopped, matcher::findFile) { matcher.match(path, it) } }
            LOG.info("Searched the module for $path:$line in ${(System.nanoTime() - startedAt) / 1_000_000} ms: $lookup")
            return lookup
        } finally {
            finished.countDown()
            progress.cancel(false)
        }
    }

    /** `true` if the code at the module's byte [offset] belongs to [line] (1-based) of the file at [path]. */
    fun isAtLine(offset: Int, path: String, line: Int): Boolean {
        val position = positionAt(offset) ?: return false
        return position.line == line && matcher.match(path, position.path) == SourceFileMatch.SAME
    }

    /**
     * The source position of the code at the module's byte [offset]. [otherFile] finds the file of a DWARF path that does not
     * exist where the module says.
     */
    fun sourcePositionAt(offset: Int, otherFile: (dwarfPath: String) -> VirtualFile?): XSourcePosition? {
        val position = positionAt(offset) ?: return null
        val file = matcher.findFile(position.path)?.let(LocalFileSystem.getInstance()::findFileByPath)
            ?: otherFile(position.path)
            ?: return null
        return XDebuggerUtil.getInstance().createPosition(file, position.line - 1)
    }

    private fun positionAt(offset: Int): WasmSourcePosition? {
        onUse(LineTableUse.POSITION)
        return lock.withLock { lines?.positionAt(offset) }
    }

    private fun showProgressUntil(finished: CountDownLatch) {
        val moduleName = modulePath.orEmpty().replace('\\', '/').substringAfterLast('/')
        val title = HexanaBundle.message("wasm.debug.source.lines.progress", moduleName)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || finished.count == 0L) return@invokeLater
            object : Task.Backgroundable(project, title, false) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    finished.await()
                }
            }.queue()
        }
    }

    private companion object {
        val LOG = Logger.getInstance(WasmSourceLineSearch::class.java)
        const val PROGRESS_DELAY_MS = 1_000L
    }
}
