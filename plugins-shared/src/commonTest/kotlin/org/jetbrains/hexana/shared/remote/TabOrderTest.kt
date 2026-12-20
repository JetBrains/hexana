package org.jetbrains.hexana.shared.remote

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.shared.CellValue
import org.jetbrains.hexana.shared.ColumnDescriptor
import org.jetbrains.hexana.shared.GroupedTableTabDescriptor
import org.jetbrains.hexana.shared.TabPriority
import org.jetbrains.hexana.shared.TableTabDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The strip order of table tabs. [orderTableTabs] is the rule `HexanaPanel` applied inline before it was
 * extracted: sort by priority, then registry provider index, keep the order within a provider (ordinary
 * tabs before grouped ones), then move the Low tabs behind the fixed tabs.
 */
class TabOrderTest {
    private class Entry(
        val name: String,
        val priority: TabPriority,
        val providerIndex: Int,
        val indexInProvider: Int,
        val subIndex: Int = 0,
    )

    private fun key(entry: Entry) = TabOrderKey(entry.priority, entry.providerIndex, entry.indexInProvider, entry.subIndex)

    private fun order(vararg entries: Entry): OrderedTabs<Entry> = orderTableTabs(entries.toList(), ::key)

    private fun OrderedTabs<Entry>.names(): Pair<List<String>, List<String>> = normal.map { it.name } to low.map { it.name }

    @Test
    fun idsAreProviderIndexAndName() {
        assertEquals("2:Symbols", RemoteTabIds.tab(2, "Symbols"))
        assertEquals("0:Sections", RemoteTabIds.tab(0, "Sections"))
    }

    @Test
    fun aNameWithColonsAndSlashesIsKeptVerbatim() {
        assertEquals("1:Strings: ascii/utf-8", RemoteTabIds.tab(1, "Strings: ascii/utf-8"))
    }

    @Test
    fun aProviderPlaceholderIdEndsInStar() {
        assertEquals("3:*", RemoteTabIds.provider(3))
        assertEquals("12:*", RemoteTabIds.provider(12))
    }

    @Test
    fun anInnerTabIdIsItsGroupIdAndName() {
        assertEquals("1:Debug/Info", RemoteTabIds.inner("1:Debug", "Info"))
        assertEquals("4:Group/Inner tab", RemoteTabIds.inner(RemoteTabIds.tab(4, "Group"), "Inner tab"))
    }

    @Test
    fun priorityComesBeforeProviderIndex() {
        val result = order(
            Entry("medium-first-provider", TabPriority.Medium, 0, 0),
            Entry("high-last-provider", TabPriority.High, 9, 0),
        )
        assertEquals(listOf("high-last-provider", "medium-first-provider") to emptyList(), result.names())
    }

    @Test
    fun providerIndexOrdersTabsOfEqualPriority() {
        val result = order(
            Entry("c", TabPriority.High, 5, 0),
            Entry("a", TabPriority.High, 1, 0),
            Entry("b", TabPriority.High, 3, 0),
        )
        assertEquals(listOf("a", "b", "c") to emptyList(), result.names())
    }

    @Test
    fun tabsOfOneProviderKeepTheirOrderAndGroupedTabsFollowOrdinaryOnes() {
        // Provider 1 yields ordinary tabs at 0 and 1 and a grouped tab at 2, as HexanaPanel's per-provider loop did.
        val result = order(
            Entry("grouped", TabPriority.High, 1, 2),
            Entry("second", TabPriority.High, 1, 1),
            Entry("first", TabPriority.High, 1, 0),
        )
        assertEquals(listOf("first", "second", "grouped") to emptyList(), result.names())
    }

    @Test
    fun equalKeysKeepTheirInputOrder() {
        val result = order(
            Entry("x", TabPriority.High, 2, 0),
            Entry("y", TabPriority.High, 2, 0),
            Entry("z", TabPriority.High, 2, 0),
        )
        assertEquals(listOf("x", "y", "z") to emptyList(), result.names())
    }

    @Test
    fun lowTabsAreSplitOutInTheirOwnOrder() {
        val result = order(
            Entry("strings", TabPriority.Low, 2, 0),
            Entry("headers", TabPriority.High, 1, 0),
            Entry("size", TabPriority.Low, 1, 2),
        )
        assertEquals(listOf("headers") to listOf("size", "strings"), result.names())
    }

    // ---- subIndex: the last key, non-zero only for a tab the language server's remainder placeholder resolved

    @Test
    fun subIndexDefaultsToZero() {
        assertEquals(0, TabOrderKey(TabPriority.High, 1, 2).subIndex)
    }

    @Test
    fun subIndexIsTheLastKey() {
        val result = order(
            Entry("next", TabPriority.High, 4, 4, 0),
            Entry("remainder", TabPriority.High, 4, 3, 1),
            Entry("anchor", TabPriority.High, 4, 3, 0),
        )
        assertEquals(listOf("anchor", "remainder", "next") to emptyList(), result.names())
    }

    @Test
    fun remaindersOfOneAnchorSortBySubIndex() {
        val result = order(
            Entry("B2", TabPriority.High, 0, 0, 2),
            Entry("C", TabPriority.High, 0, 1, 0),
            Entry("B1", TabPriority.High, 0, 0, 1),
            Entry("A", TabPriority.High, 0, 0, 0),
            Entry("D", TabPriority.High, 0, 1, 1),
        )
        assertEquals(listOf("A", "B1", "B2", "C", "D") to emptyList(), result.names())
    }

    @Test
    fun aRemainderAnchoredBeforeEveryNameSortsFirstInItsProvider() {
        val result = order(
            Entry("Y", TabPriority.High, 2, 0, 0),
            Entry("X", TabPriority.High, 2, -1, 1),
            Entry("other provider", TabPriority.High, 1, 9, 0),
        )
        assertEquals(listOf("other provider", "X", "Y") to emptyList(), result.names())
    }

    @Test
    fun aMediumTabWithASmallerIndexStillSortsAfterEveryHighTab() {
        val result = order(
            Entry("medium", TabPriority.Medium, 0, 0, 0),
            Entry("high remainder", TabPriority.High, 0, 3, 1),
            Entry("high", TabPriority.High, 0, 4, 0),
        )
        assertEquals(listOf("high remainder", "high", "medium") to emptyList(), result.names())
    }

    @Test
    fun aTabInfoOmitsSubIndexZeroAndCarriesAnyOther() {
        val descriptor = TableTabDescriptor("T", listOf(ColumnDescriptor("A") { CellValue(it) }), rowCount = 1)
        val plain = TableWire.encodeTabInfo(descriptor, "0:T", providerIndex = 0, indexInProvider = 3)
        assertNull(plain["subIndex"], "subIndex 0 is not sent")
        val remainder = TableWire.encodeTabInfo(descriptor, "0:T", providerIndex = 0, indexInProvider = 3, subIndex = 1)
        assertEquals(1, remainder["subIndex"]?.jsonPrimitive?.int)

        val group = GroupedTableTabDescriptor("G", listOf(descriptor, descriptor))
        assertNull(assertNotNull(TableWire.encodeGroupInfo(group, "0:G", providerIndex = 0, indexInProvider = 2))["subIndex"])
        val remainderGroup = assertNotNull(TableWire.encodeGroupInfo(group, "0:G", providerIndex = 0, indexInProvider = 2, subIndex = 2))
        assertEquals(2, remainderGroup["subIndex"]?.jsonPrimitive?.int)
    }

    @Test
    fun anEmptyListOrdersToNothing() {
        assertEquals(emptyList<String>() to emptyList(), order().names())
    }

    @Test
    fun pinnedFixtureAcrossProvidersAndPriorities() {
        // Input in a scrambled order; the expectation is what HexanaPanel's
        // `sortWith(compareBy(priority).thenBy(providerIndex))` plus the Low partition produced.
        val result = order(
            Entry("Strings", TabPriority.Low, 2, 0),
            Entry("Headers", TabPriority.High, 1, 0),
            Entry("Symbols", TabPriority.Medium, 0, 0),
            Entry("Problems", TabPriority.High, 9, 0),
            Entry("Imports", TabPriority.High, 0, 1),
            Entry("Notes", TabPriority.Medium, 1, 3),
            Entry("Sections", TabPriority.High, 1, 1),
            Entry("Size", TabPriority.Low, 1, 2),
            Entry("Debug group", TabPriority.High, 1, 2),
        )
        assertEquals(
            listOf("Imports", "Headers", "Sections", "Debug group", "Problems", "Symbols", "Notes") to
                listOf("Size", "Strings"),
            result.names(),
        )
    }
}
