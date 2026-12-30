package org.jetbrains.hexana

import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.extensions.PluginDescriptor

/**
 * Hexana's own plugin coordinates, resolved from the plugin descriptor.
 *
 * Single source of truth: this lookup was previously copy-pasted into the
 * what's-new, feedback-context, and issue-link paths, and the PostHog
 * `plugin_version` property would have made a fourth copy. The descriptor is
 * unavailable in unit tests and wherever else the classes are not loaded by a
 * plugin class loader, which is what [UNKNOWN_VERSION] covers.
 */
object HexanaPluginInfo {
    const val PLUGIN_ID: String = "org.jetbrains.hexana"

    /** Reported as the version when the plugin descriptor cannot be resolved. */
    const val UNKNOWN_VERSION: String = "unknown"

    /** The descriptor from Hexana's own class loader, or null when that loader is not a plugin class loader. */
    val descriptor: PluginDescriptor?
        get() = (HexanaPluginInfo::class.java.classLoader as? PluginAwareClassLoader)?.pluginDescriptor

    /** The plugin version, or [UNKNOWN_VERSION] when the descriptor is unavailable. */
    val version: String
        get() = descriptor?.version ?: UNKNOWN_VERSION
}
