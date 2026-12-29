package org.jetbrains.hexana.debugger

import org.jetbrains.hexana.debugger.local.NativeDebugSupport
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeDebugSupportTest {
    @Test
    fun supportedFrom262On() {
        val answers = listOf(252, 261, 262, 263).associateWith { NativeDebugSupport.isSupported(it, isWindows = false) }
        assertEquals(mapOf(252 to false, 261 to false, 262 to true, 263 to true), answers)
    }

    @Test
    fun neverSupportedOnWindows() {
        val supported = listOf(252, 261, 262, 263).filter { NativeDebugSupport.isSupported(it, isWindows = true) }
        assertEquals(emptyList<Int>(), supported)
    }
}
