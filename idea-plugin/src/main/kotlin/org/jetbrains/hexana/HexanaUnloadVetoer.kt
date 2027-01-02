package org.jetbrains.hexana

import com.intellij.ide.plugins.DynamicPluginVetoer
import com.intellij.ide.plugins.IdeaPluginDescriptor

/**
 * Lets Hexana be installed without a restart of the IDE, but not updated, disabled or uninstalled. An unload would drop the
 * breakpoints of open projects, and the old classes would stay in memory. `require-restart` in `plugin.xml` would block the first
 * install too. At that time this class is not loaded yet.
 */
// Without this, Kotlin generates an override of vetoPluginLoad, which is internal API.
@JvmDefaultWithoutCompatibility
internal class HexanaUnloadVetoer : DynamicPluginVetoer {
    override fun vetoPluginUnload(pluginDescriptor: IdeaPluginDescriptor): String? =
        if (pluginDescriptor.pluginId.idString == HexanaPluginInfo.PLUGIN_ID) HexanaBundle.message("hexana.unload.needs.restart") else null
}
