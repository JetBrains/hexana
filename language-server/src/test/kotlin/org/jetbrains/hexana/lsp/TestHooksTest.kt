package org.jetbrains.hexana.lsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TestHooksTest {
    private fun assertInactive(hooks: TestHooks) {
        assertFalse(hooks.isActive)
        assertEquals(TestHooks.NONE.delayOpenMs, hooks.delayOpenMs)
        assertEquals(TestHooks.NONE.delayTabMs, hooks.delayTabMs)
        assertEquals(TestHooks.NONE.failTab, hooks.failTab)
        assertEquals(TestHooks.NONE.failTableRows, hooks.failTableRows)
        assertEquals(0L, hooks.delayProviderTabsMs)
        assertFalse(hooks.failProviderTabs)
        assertFalse(hooks.failStructure)
    }

    @Test
    fun `delayProviderTabs`() {
        val hooks = TestHooks.parse("delayProviderTabs=8000")
        assertTrue(hooks.isActive)
        assertEquals(8000L, hooks.delayProviderTabsMs)
        // It is not a named-placeholder delay.
        assertTrue(hooks.delayTabMs.isEmpty())
        assertFalse(hooks.failProviderTabs)
    }

    @Test
    fun `failProviderTabs is a flag without a value`() {
        val hooks = TestHooks.parse("failProviderTabs")
        assertTrue(hooks.isActive)
        assertTrue(hooks.failProviderTabs)
        assertTrue(hooks.failTab.isEmpty())
        assertEquals(0L, hooks.delayProviderTabsMs)
    }

    @Test
    fun `failStructure is a flag without a value`() {
        val hooks = TestHooks.parse("failStructure")
        assertTrue(hooks.isActive)
        assertTrue(hooks.failStructure)
        assertFalse(hooks.failProviderTabs)
        assertTrue(hooks.failTab.isEmpty() && hooks.failTableRows.isEmpty())
    }

    @Test
    fun `each of the seven keys alone makes the hooks active`() {
        val specs = listOf(
            "delayOpenMs=1",
            "delayTab=A:1",
            "failTab=A",
            "delayProviderTabs=1",
            "failProviderTabs",
            "failTableRows=A",
            "failStructure",
        )
        assertEquals(7, specs.size)
        for (spec in specs) assertTrue(TestHooks.parse(spec).isActive, "$spec should activate the hooks")
        assertTrue(TestHooks(delayProviderTabsMs = 1).isActive)
        assertTrue(TestHooks(failProviderTabs = true).isActive)
        assertTrue(TestHooks(failStructure = true).isActive)
    }

    @Test
    fun `all seven keys combine`() {
        val hooks = TestHooks.parse(
            "delayOpenMs=1500;delayTab=Exports:8000;failTab=Exports;delayProviderTabs=8000;failProviderTabs;" +
                "failTableRows=Symbols;failStructure",
        )
        assertEquals(1500L, hooks.delayOpenMs)
        assertEquals(mapOf("Exports" to 8000L), hooks.delayTabMs)
        assertEquals(setOf("Exports"), hooks.failTab)
        assertEquals(8000L, hooks.delayProviderTabsMs)
        assertTrue(hooks.failProviderTabs)
        assertEquals(setOf("Symbols"), hooks.failTableRows)
        assertTrue(hooks.failStructure)
    }

    @Test
    fun `unset, null and blank specs give no active hook`() {
        assertFalse(TestHooks.NONE.isActive)
        assertFalse(TestHooks().isActive)
        assertInactive(TestHooks.parse(null))
        assertInactive(TestHooks.parse(""))
        assertInactive(TestHooks.parse("   "))
    }

    @Test
    fun `delayOpenMs`() {
        val hooks = TestHooks.parse("delayOpenMs=1500")
        assertTrue(hooks.isActive)
        assertEquals(1500L, hooks.delayOpenMs)
        assertTrue(hooks.delayTabMs.isEmpty() && hooks.failTab.isEmpty() && hooks.failTableRows.isEmpty())
    }

    @Test
    fun `delayTab`() {
        val hooks = TestHooks.parse("delayTab=Symbols:8000")
        assertTrue(hooks.isActive)
        assertEquals(mapOf("Symbols" to 8000L), hooks.delayTabMs)
        assertEquals(0L, hooks.delayOpenMs)
    }

    @Test
    fun `a tab name with a space survives`() {
        assertEquals(mapOf("Load Commands" to 250L), TestHooks.parse("delayTab=Load Commands:250").delayTabMs)
    }

    @Test
    fun `failTab`() {
        val hooks = TestHooks.parse("failTab=Segments")
        assertTrue(hooks.isActive)
        assertEquals(setOf("Segments"), hooks.failTab)
        assertTrue(hooks.failTableRows.isEmpty())
    }

    @Test
    fun `failTableRows`() {
        val hooks = TestHooks.parse("failTableRows=Symbols")
        assertTrue(hooks.isActive)
        assertEquals(setOf("Symbols"), hooks.failTableRows)
        assertTrue(hooks.failTab.isEmpty())
    }

    @Test
    fun `several entries combine`() {
        val hooks = TestHooks.parse("delayTab=Symbols:8000;delayOpenMs=1500;failTab=Segments;failTableRows=Symbols")
        assertTrue(hooks.isActive)
        assertEquals(1500L, hooks.delayOpenMs)
        assertEquals(mapOf("Symbols" to 8000L), hooks.delayTabMs)
        assertEquals(setOf("Segments"), hooks.failTab)
        assertEquals(setOf("Symbols"), hooks.failTableRows)
    }

    @Test
    fun `repeated keys accumulate`() {
        val hooks = TestHooks.parse("failTab=A;failTab=B;delayTab=X:1;delayTab=Y:2;failTableRows=C;failTableRows=D")
        assertEquals(setOf("A", "B"), hooks.failTab)
        assertEquals(mapOf("X" to 1L, "Y" to 2L), hooks.delayTabMs)
        assertEquals(setOf("C", "D"), hooks.failTableRows)
    }

    @Test
    fun `empty entries between separators are skipped`() {
        val hooks = TestHooks.parse(";failTab=A;;delayOpenMs=5;")
        assertEquals(setOf("A"), hooks.failTab)
        assertEquals(5L, hooks.delayOpenMs)
    }
}
