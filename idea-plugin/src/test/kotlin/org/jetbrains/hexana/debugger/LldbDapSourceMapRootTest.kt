package org.jetbrains.hexana.debugger

import org.jetbrains.hexana.debugger.local.LldbDapLaunch
import org.junit.Assert.assertEquals
import org.junit.Test

/** A side of a pair must not become empty: `/` would fit every path, also those of the system libraries. */
class LldbDapSourceMapRootTest {
    private fun sourceMap(file: String, real: String) = LldbDapLaunch.sourceMap(emptyList(), listOf(file)) { real }

    /** `/tmp` on macOS. */
    @Test
    fun linkInTheRootFolder() {
        assertEquals(
            listOf(listOf("/private/tmp", "/tmp")),
            sourceMap("/tmp/demo/main.blood", "/private/tmp/demo/main.blood"),
        )
    }

    @Test
    fun linkToTheRootFolder() {
        assertEquals(
            listOf(listOf("/demo", "/link/demo")),
            sourceMap("/link/demo/main.blood", "/demo/main.blood"),
        )
    }
}
