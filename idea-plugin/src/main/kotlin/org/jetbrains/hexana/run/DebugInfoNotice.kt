package org.jetbrains.hexana.run

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.jetbrains.hexana.shared.WasmDebugInfoLoad
import org.jetbrains.hexana.shared.logLine
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tells the user once per debug session that Hexana could not read all debug info. [fileName] is null for an attached
 * module without a local file.
 */
internal class DebugInfoNotice(private val project: Project, private val fileName: String?, private val kind: Kind) {
    /** Who reads the debug info: only Hexana, or LLDB too. */
    enum class Kind { CDP, LLDB }

    private val reported = AtomicBoolean(false)

    /** [loads] are the results of all resolvers of the session. */
    fun report(loads: List<WasmDebugInfoLoad<*>>) {
        val incomplete = loads.filter { it.missing.isNotEmpty() }
        if (incomplete.isEmpty() || !reported.compareAndSet(false, true)) return

        // The resolvers read the same units, so their failed units are not added up.
        val all = WasmDebugInfoLoad(
            resolver = null,
            missing = incomplete.flatMapTo(mutableSetOf()) { it.missing },
            failedUnits = incomplete.maxOf { it.failedUnits },
            firstCause = incomplete.firstNotNullOfOrNull { it.firstCause },
        )
        LOG.warn(all.logLine(fileName), all.firstCause)
        notifyIncompleteDebugInfo(project, fileName, kind, all.missing)
    }

    private companion object {
        val LOG = Logger.getInstance(DebugInfoNotice::class.java)
    }
}
