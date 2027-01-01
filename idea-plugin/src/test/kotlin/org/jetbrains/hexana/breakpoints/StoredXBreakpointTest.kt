package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType

/** What an IDE restart does to the XBreakpoints: they are stored, and loaded again. */
class StoredXBreakpointTest : BreakpointMirrorTestCase() {

    fun testStoredBreakpoint_keepsItsRegistryId() {
        val id = addMirrored()
        // The class of the state is internal in the platform.
        @Suppress("UNCHECKED_CAST")
        val debugger = XDebuggerManager.getInstance(project) as PersistentStateComponent<Any>
        val state = debugger.state!!
        val stored = XmlSerializer.serialize(state)

        debugger.loadState(XmlSerializer.deserialize(stored, state.javaClass))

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
