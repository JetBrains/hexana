package org.jetbrains.hexana.vscode

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the panel draws its tab strip. */
class TabListVisibilityTest {
    private fun tab(statusItem: Boolean = false) = PanelTab("T", statusItem = statusItem) { _ -> }

    @Test
    fun aLoneOrdinaryTabHasNoStrip() {
        assertFalse(showsTabList(listOf(tab()), hasScriptTabs = false))
        assertFalse(showsTabList(emptyList(), hasScriptTabs = false))
    }

    @Test
    fun severalTabsOrAScriptTabHaveAStrip() {
        assertTrue(showsTabList(listOf(tab(), tab()), hasScriptTabs = false))
        assertTrue(showsTabList(listOf(tab()), hasScriptTabs = true))
    }

    @Test
    fun aLoneStatusItemHasAStripSoItsLinkCanBeReached() {
        assertTrue(showsTabList(listOf(tab(statusItem = true)), hasScriptTabs = false))
    }
}
