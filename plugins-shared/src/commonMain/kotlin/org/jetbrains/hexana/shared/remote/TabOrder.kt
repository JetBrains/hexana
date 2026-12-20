package org.jetbrains.hexana.shared.remote

import org.jetbrains.hexana.shared.TabPriority

/**
 * Where a table tab sits in the strip: by [priority], then registry [providerIndex], then
 * [indexInProvider] (ordinary tabs in `tableTabs` order, then grouped tabs in `groupedTabs` order), then [subIndex].
 *
 * [subIndex] is `0` for every tab a host computes in process and for every tab the language server resolves by name.
 * A tab the provider's cheap name probe did not advertise gets the probe index of the nearest advertised name before it
 * as [indexInProvider] and `1, 2, …` as [subIndex], so it lands where the in-process order puts it.
 */
class TabOrderKey(val priority: TabPriority, val providerIndex: Int, val indexInProvider: Int, val subIndex: Int = 0)

/**
 * Table tabs in strip order, split as `HexanaPanel` places them: [normal] before the fixed tabs
 * (WAT, Dependencies, extra tabs) and [low] after them.
 */
class OrderedTabs<T>(val normal: List<T>, val low: List<T>)

/** The one ordering rule for table tabs, shared by `HexanaPanel`, the language server and the remote webview. */
fun <T> orderTableTabs(entries: List<T>, key: (T) -> TabOrderKey): OrderedTabs<T> {
    // sortedWith is stable, so entries with equal keys keep their input order.
    val sorted = entries.sortedWith(
        compareBy<T> { key(it).priority }
            .thenBy { key(it).providerIndex }
            .thenBy { key(it).indexInProvider }
            .thenBy { key(it).subIndex },
    )
    val (low, normal) = sorted.partition { key(it).priority == TabPriority.Low }
    return OrderedTabs(normal, low)
}

/** Ids of remote tabs and placeholders. */
object RemoteTabIds {
    /** `"<providerIndex>:<name>"`, for an ordinary or grouped tab. */
    fun tab(providerIndex: Int, name: String): String = "$providerIndex:$name"

    /** `"<providerIndex>:*"`, the placeholder of a provider without a cheap name probe. */
    fun provider(providerIndex: Int): String = "$providerIndex:*"

    /** `"<providerIndex>:+"`, the hidden placeholder for the tabs a provider's cheap name probe did not advertise. */
    fun remainder(providerIndex: Int): String = "$providerIndex:+"

    /** `"<groupId>/<innerName>"`. */
    fun inner(groupId: String, innerName: String): String = "$groupId/$innerName"
}
