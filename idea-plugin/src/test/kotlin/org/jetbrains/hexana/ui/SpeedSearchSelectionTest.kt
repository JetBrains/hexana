package org.jetbrains.hexana.ui

import androidx.compose.foundation.lazy.LazyListState
import org.jetbrains.jewel.foundation.lazy.SelectableLazyListKey
import org.jetbrains.jewel.foundation.lazy.SelectableLazyListState
import org.junit.Assert.assertEquals
import org.junit.Test

/** Keyboard selection while the speed search is open. The callers give the matching indexes in search order. */
class SpeedSearchSelectionTest {
    private val keys = listOf(
        SelectableLazyListKey.Selectable("a"),
        SelectableLazyListKey.NotSelectable("header"),
        SelectableLazyListKey.Selectable("c"),
        SelectableLazyListKey.Selectable("d"),
    )
    private val state = SelectableLazyListState(LazyListState()).apply {
        selectedKeys = setOf("a")
        lastActiveItemIndex = 0
    }

    @Test
    fun nextSelectsTheFirstMatchBelow() {
        selectFirst(keys, state, listOf(2, 3))
        assertSelection(setOf("c"), 2)
    }

    @Test
    fun previousSelectsTheNearestMatchAbove() {
        // For "previous" the caller reverses the indexes.
        selectFirst(keys, state, listOf(3, 2, 0))
        assertSelection(setOf("d"), 3)
    }

    @Test
    fun aRowThatCannotBeSelectedIsSkipped() {
        selectFirst(keys, state, listOf(1, 3))
        assertSelection(setOf("d"), 3)
    }

    @Test
    fun noMatchesChangeNothing() {
        selectFirst(keys, state, emptyList())
        assertSelection(setOf("a"), 0)
    }

    @Test
    fun onlyRowsThatCannotBeSelectedChangeNothing() {
        selectFirst(keys, state, listOf(1))
        assertSelection(setOf("a"), 0)
    }

    private fun assertSelection(selected: Set<Any>, activeIndex: Int) {
        assertEquals(selected, state.selectedKeys)
        assertEquals(activeIndex, state.lastActiveItemIndex)
    }
}
