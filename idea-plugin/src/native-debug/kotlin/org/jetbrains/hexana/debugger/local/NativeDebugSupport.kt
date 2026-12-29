package org.jetbrains.hexana.debugger.local

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.hexana.debugger.api.NativeDebugProvider

/** Where native debugging is offered. The runner and both breakpoint types ask here. */
internal object NativeDebugSupport {
    val PROVIDERS: ExtensionPointName<NativeDebugProvider> =
        ExtensionPointName("org.jetbrains.hexana.nativeDebugProvider")

    /** The platform's DAP client exists before 2026.2 too, but Hexana's use of it is only tested from there on. */
    fun isSupported(
        baseline: Int = ApplicationInfo.getInstance().build.baselineVersion,
        isWindows: Boolean = SystemInfo.isWindows,
    ): Boolean = baseline >= 262 && !isWindows

    fun hasProvider(): Boolean = PROVIDERS.hasAnyExtensions()
}
