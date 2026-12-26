package org.jetbrains.hexana.shared

private const val MAX_NAMED_IMPORTS = 3
private const val MAX_NAMED_FILES = 5

/**
 * The warning about files that were skipped while an import of [search] stayed without a provider, or `null` when no
 * import is open or no file was skipped. Files inside one of [scanRoots] are named relative to it
 * (to the innermost one when roots are nested).
 *
 * The result is plain text; each host escapes it for its own surface.
 */
fun skippedFilesMessage(search: DependencySearch, scanRoots: List<String>): String? {
    val imports = search.openImports
    val files = search.skippedFiles
    if (imports.isEmpty() || files.isEmpty()) return null

    val importNames = nameSome(imports.map { "'$it'" }, MAX_NAMED_IMPORTS)
    val fileNames = nameSome(files.map { relativeToRoot(it, scanRoots) }, MAX_NAMED_FILES)
    val they = if (files.size == 1) "it" else "they"
    val theseImports = if (imports.size == 1) "this import" else "these imports"
    return "No component was found that exports $importNames. " +
        "Skipped because $they could not be read completely: $fileNames. Starting without $theseImports."
}

private fun nameSome(names: List<String>, limit: Int): String {
    val named = names.take(limit).joinToString()
    return if (names.size > limit) "$named and ${names.size - limit} more" else named
}

private fun relativeToRoot(path: String, scanRoots: List<String>): String {
    // Roots can be nested: a workspace inside the project.
    val prefix = scanRoots.map { withForwardSlashes(it).trimEnd('/') + "/" }
        .filter { withForwardSlashes(path).startsWith(it) }
        .maxByOrNull { it.length }
    return if (prefix == null) path else path.substring(prefix.length)
}
