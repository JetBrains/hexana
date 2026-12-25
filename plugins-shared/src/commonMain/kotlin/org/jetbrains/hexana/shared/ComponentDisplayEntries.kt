package org.jetbrains.hexana.shared

import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.wasm.components.WasmComponentExport
import org.jetbrains.hexana.wasm.components.WasmComponentImport

/**
 * The entries of a list that could be decoded, for display only. A list is not [complete] when at least one of
 * its sections stopped at an entry that could not be read; the entries before that point are kept.
 *
 * Code that answers a question about the whole component (a WAT text, a dependency resolution, a compatibility
 * check) must use the strict lists of [WasmComponentBinaryProvider], which throw instead of dropping entries.
 */
class DecodedEntries<T>(val entries: List<T>, val complete: Boolean)

/** The imports of [provider] that can be decoded, over all import sections. */
fun decodedComponentImports(provider: WasmComponentBinaryProvider): DecodedEntries<WasmComponentImport> =
    joinDecoded(provider.wasmModule?.importSection.orEmpty().map { with(it) { provider.bytes.scanPartial() } })

/** The exports of [provider] that can be decoded, over all export sections. */
fun decodedComponentExports(provider: WasmComponentBinaryProvider): DecodedEntries<WasmComponentExport> =
    joinDecoded(provider.wasmModule?.exportSection.orEmpty().map { with(it) { provider.bytes.scanPartial() } })

/** Joins the results of a partial scan of each section: the decoded entries and the offset of the failure, if any. */
private fun <T> joinDecoded(sections: List<Pair<List<T>, Int?>>): DecodedEntries<T> =
    DecodedEntries(sections.flatMap { it.first }, sections.all { it.second == null })

/** The number of entries as text, for example `3`, or `1 (incomplete)` when a part of the list could not be read. */
fun entryCountLabel(count: Int, complete: Boolean): String = if (complete) "$count" else "$count (incomplete)"

/** The line above a list that has entries but is not complete, else `null`. [what] is a plural noun such as `imports`. */
fun <T> DecodedEntries<T>.prologueText(what: String): String? =
    if (complete || entries.isEmpty()) null else "Some $what could not be read. See the Problems tab."

/** The text in place of a list in which nothing could be read, else `null`. [what] is a plural noun such as `imports`. */
fun <T> DecodedEntries<T>.emptyMessage(what: String): String? =
    if (complete || entries.isNotEmpty()) null else "No $what could be read. See the Problems tab."

/** [prologueText] or [emptyMessage], whichever applies; `null` for a complete list. */
fun <T> DecodedEntries<T>.incompleteText(what: String): String? = prologueText(what) ?: emptyMessage(what)

/**
 * The export count of a nested component for a graph node, or `exports incomplete` when a part of its exports
 * could not be read. [listIndex] is a position in [WasmComponentBinaryProvider.nestedComponents].
 */
fun nestedExportsLabel(provider: WasmComponentBinaryProvider, listIndex: Int): String {
    val nested = provider.nestedComponents[listIndex]
    val exports = joinDecoded(nested.component.exportSection.map { with(it) { nested.buffer.scanPartial() } })
    return if (exports.complete) "${exports.entries.size} exports" else "exports incomplete"
}
