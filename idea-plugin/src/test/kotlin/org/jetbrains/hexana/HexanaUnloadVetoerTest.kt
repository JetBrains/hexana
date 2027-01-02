package org.jetbrains.hexana

import com.intellij.ide.plugins.DynamicPluginVetoer
import com.intellij.ide.plugins.DynamicPlugins
import com.intellij.ide.plugins.PluginMainDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Hexana can be loaded into a running IDE, but not unloaded from it. */
class HexanaUnloadVetoerTest : BasePlatformTestCase() {
    private val vetoers = ExtensionPointName<DynamicPluginVetoer>("com.intellij.ide.dynamicPluginVetoer")
    private val hexana get() = PluginManagerCore.getPlugin(PluginId.getId(HexanaPluginInfo.PLUGIN_ID)) as PluginMainDescriptor

    /**
     * The platform cannot check the load of a plugin that is already loaded, so this checks the unload. The unload check covers
     * the same extension point rules. It runs without the vetoer, which is not there either when Hexana is installed for the
     * first time.
     */
    fun testNothingInTheDescriptorNeedsARestart() {
        assertFalse("plugin.xml has require-restart, so the first install needs a restart", hexana.isRequireRestart)
        ExtensionTestUtil.maskExtensions(vetoers, vetoers.extensionList.filter { it !is HexanaUnloadVetoer }, testRootDisposable)
        assertNull(DynamicPlugins.validateCanUnloadWithoutRestart(hexana))
    }

    fun testUnloadNeedsARestart() {
        val reason = DynamicPlugins.validateCanUnloadWithoutRestart(hexana)
        assertNotNull("the platform would unload Hexana in a running IDE", reason)
        assertTrue(reason, HexanaBundle.message("hexana.unload.needs.restart") in reason!!)
    }

    fun testOtherPluginsAreNotRefused() {
        val refused = PluginManagerCore.plugins.filter { HexanaUnloadVetoer().vetoPluginUnload(it) != null }
        assertTrue("only one plugin is loaded", PluginManagerCore.plugins.size > 1)
        assertEquals(listOf(HexanaPluginInfo.PLUGIN_ID), refused.map { it.pluginId.idString })
    }
}
