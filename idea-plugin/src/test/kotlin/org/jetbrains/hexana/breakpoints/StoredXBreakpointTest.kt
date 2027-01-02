package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.application.runWriteAction
import com.intellij.xdebugger.breakpoints.XBreakpointType

/** What an IDE restart does to the XBreakpoints: they are stored, and loaded again. */
class StoredXBreakpointTest : BreakpointMirrorTestCase() {

    fun testStoredBreakpoint_keepsItsRegistryId() {
        val id = addMirrored()

        loadXbps(storedXbps())

        assertEquals(listOf(id), xbps().map { it.properties?.registryId })
    }

    fun testFindOrphans() {
        val known = addMirrored()
        val type = XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(HexanaBinaryBreakpointType::class.java)
        val orphans = listOf("", "removed").map { id ->
            runWriteAction { manager.addBreakpoint(type, HexanaBinaryBreakpointProperties().apply { registryId = id }) }
        }
        try {
            assertEquals(orphans.toSet(), findOrphans(registry, xbps()).toSet())
            assertNotNull(xbpOrNull(known))
        } finally {
            runWriteAction { orphans.forEach(manager::removeBreakpoint) }
        }
    }
}
