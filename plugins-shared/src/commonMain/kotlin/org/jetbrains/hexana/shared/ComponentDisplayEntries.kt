package org.jetbrains.hexana.shared

import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.wasm.components.WasmAliasSection
import org.jetbrains.hexana.wasm.components.WasmComponentExport
import org.jetbrains.hexana.wasm.components.WasmComponentImport
import org.jetbrains.hexana.wasm.components.WasmComponentImportSection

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

/** The start of the id of a nested component without a known number; the position in the list follows. */
private const val UNNUMBERED_COMPONENT_PREFIX = "unnumbered-component:"

/** What a dependency graph shows for one nested component. */
class NestedComponentNode(val id: String, val label: String, val sublabel: String)

/**
 * The graph nodes of [WasmComponentBinaryProvider.nestedComponents], in the same order.
 *
 * Component numbers are given in file order, and an import or alias section with an unreadable entry hides an
 * unknown number of components. So a nested component before the first such section keeps its number, and every
 * one after it has none: its label is the offset of its bytes.
 *
 * Edges name their source as `component:<number>`. The id of a node without a number has another form, so that
 * no edge can start at it.
 *
 * The rule must change together with the count in [WasmComponentBinaryProvider.nestedComponents].
 */
fun nestedComponentNodes(provider: WasmComponentBinaryProvider): List<NestedComponentNode> {
    val firstUnreadable = provider.wasmModule?.sections?.firstOrNull { section ->
        when (section) {
            is WasmComponentImportSection -> with(section) { provider.bytes.scanPartial() }.second != null
            is WasmAliasSection -> with(section) { provider.bytes.scanAliasesPartial() }.second != null
            else -> false
        }
    }
    return provider.nestedComponents.mapIndexed { i, nested ->
        val exports = nestedExportsLabel(provider, i)
        if (firstUnreadable == null || nested.section.sectionOffset < firstUnreadable.sectionOffset) {
            NestedComponentNode("component:${nested.componentIndex}", "component ${nested.componentIndex}", exports)
        } else {
            NestedComponentNode(
                "$UNNUMBERED_COMPONENT_PREFIX$i",
                "component @${nested.section.contentOffset.toHexString()}",
                "number unknown, $exports",
            )
        }
    }
}

/** The line above a graph with the nodes [nodeIds], or `null` when each nested component among them has a number. */
fun unnumberedComponentsText(nodeIds: Iterable<String>): String? =
    if (nodeIds.none { it.startsWith(UNNUMBERED_COMPONENT_PREFIX) }) null
    else "Some nested components have no known number, so their edges are not shown. See the Problems tab."
