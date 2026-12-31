package org.jetbrains.hexana.run

import org.jetbrains.hexana.shared.SourceFileMatch
import org.jetbrains.hexana.shared.pathTailIdentifiesFile

/**
 * Decides whether a path from the line table of the module at [modulePath] is the file of a breakpoint. A session gets the
 * breakpoints of the whole project, so an equal file name proves nothing.
 *
 * [existingFile] returns the canonical path of the file at an absolute path, or null if there is none.
 */
internal class WasmSourceFileMatcher(
    modulePath: String,
    projectFolder: String?,
    private val existingFile: (String) -> String?,
) {
    /** Where relative paths can start, the most likely folder first. */
    private val folders: List<String> = run {
        val parents = generateSequence(parentOf(normalize(modulePath)), ::parentOf)
        val project = projectFolder?.let(::normalize)
        if (project != null && normalize(modulePath).startsWith("${project.trimEnd('/')}/")) {
            parents.takeWhile { it != project }.toList() + project
        } else {
            parents.take(3).toList() + listOfNotNull(project)
        }
    }

    fun match(breakpointPath: String, dwarfPath: String): SourceFileMatch {
        val breakpointFile = normalize(breakpointPath)
        val sourceFile = normalize(dwarfPath)
        if (sourceFile.substringAfterLast('/') != breakpointFile.substringAfterLast('/')) return SourceFileMatch.DIFFERENT
        findFile(sourceFile)?.let { found ->
            val isSame = found == (existingFile(breakpointFile) ?: breakpointFile)
            return if (isSame) SourceFileMatch.SAME else SourceFileMatch.DIFFERENT
        }
        // The module was built elsewhere, so only the names of the folders can tell.
        val isTailComparable = isAbsolute(sourceFile) || breakpointFile.endsWith("/$sourceFile")
        val isSame = isTailComparable && pathTailIdentifiesFile(breakpointFile, sourceFile)
        return if (isSame) SourceFileMatch.SAME else SourceFileMatch.UNCERTAIN
    }

    /** The canonical path of the file that [dwarfPath] means on this machine, or null if there is none. */
    fun findFile(dwarfPath: String): String? {
        val path = normalize(dwarfPath)
        return when {
            path.isEmpty() -> null
            isAbsolute(path) -> existingFile(path)
            else -> folders.firstNotNullOfOrNull { existingFile(normalize("$it/$path")) }
        }
    }

    private companion object {
        val WINDOWS_ROOT = Regex("^[A-Za-z]:/")

        fun isAbsolute(path: String): Boolean = path.startsWith("/") || WINDOWS_ROOT.containsMatchIn(path)

        fun parentOf(path: String): String? = path.substringBeforeLast('/', "").ifEmpty { null }

        /** [path] with `/` as separator and without `.` and `..`, except for `..` at the start of a relative path. */
        fun normalize(path: String): String {
            val separated = path.replace('\\', '/')
            val names = ArrayDeque<String>()
            for (name in separated.split('/')) {
                when {
                    name.isEmpty() || name == "." -> {}
                    name == ".." && names.isNotEmpty() && names.last() != ".." -> names.removeLast()
                    else -> names.addLast(name)
                }
            }
            return names.joinToString("/", prefix = if (separated.startsWith("/")) "/" else "")
        }
    }
}
