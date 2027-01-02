package org.jetbrains.hexana.breakpoints

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointType
import org.jdom.Element
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity

/**
 * The real registry, the real [XBreakpointMirror] and the platform's breakpoint manager. The mirror lives as long as the
 * light project, so every test starts and ends with both stores empty.
 */
abstract class BreakpointMirrorTestCase : BasePlatformTestCase() {

    protected val identity = BinaryIdentity(contentSha256 = "mirror-test", elfBuildId = null)
    protected val registry get() = BinaryBreakpointRegistry.getInstance(project)
    internal val mirror get() = XBreakpointMirror.getInstance(project)
    protected val manager get() = XDebuggerManager.getInstance(project).breakpointManager
    private var nextOffset = 0x10L

    override fun setUp() {
        super.setUp()
        mirror
        clearStores()
    }

    override fun tearDown() {
        try {
            clearStores()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun clearStores() {
        registry.loadState(BinaryBreakpointRegistryState())
        settle()
        val left = xbps().toList()
        // Otherwise all later tests of the light project would fail too.
        left.forEach(manager::removeBreakpoint)
        assertEquals("the stores are empty", emptyList<Any>(), left)
    }

    protected fun xbps(): Collection<XBreakpoint<HexanaBinaryBreakpointProperties>> =
        manager.getBreakpoints(XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(HexanaBinaryBreakpointType::class.java))

    protected fun xbpOrNull(id: String): XBreakpoint<HexanaBinaryBreakpointProperties>? =
        xbps().singleOrNull { it.properties?.registryId == id }

    protected fun xbp(id: String): XBreakpoint<HexanaBinaryBreakpointProperties> = xbpOrNull(id) ?: error("no XBreakpoint for $id")

    protected fun entryOrNull(id: String): BinaryBreakpoint? = registry.breakpoints.value.singleOrNull { it.id == id }

    protected fun entry(id: String): BinaryBreakpoint = entryOrNull(id) ?: error("no registry entry for $id")

    /** Sets a breakpoint as a left click does. The events that create its XBreakpoint have not run yet. */
    protected fun toggleNew(): String {
        val before = registry.breakpoints.value.map { it.id }.toSet()
        val offset = nextOffset++
        val anchor = BinaryAnchor.Wasm(funcIdx = 0, byteOffset = offset, funcName = "f", instrOrdinal = offset.toInt())
        assertTrue(registry.toggle(identity, anchor, null))
        return registry.breakpoints.value.single { it.id !in before }.id
    }

    /** A breakpoint that is in both stores. */
    protected fun addMirrored(): String = toggleNew().also { id ->
        waitFor("the XBreakpoint is created") { xbpOrNull(id) != null }
        settle()
    }

    protected fun assertBoth(id: String, enabled: Boolean) {
        assertEquals("the registry", enabled, entry(id).enabled)
        assertEquals("the XBreakpoint", enabled, xbp(id).isEnabled)
    }

    /**
     * Waits until the mirror has worked off every change made so far. The mirror handles changes in order, so all are done
     * when a breakpoint that is added now has come and gone.
     */
    protected fun settle() {
        val last = toggleNew()
        waitFor("the mirror gets to the last change") { xbpOrNull(last) != null }
        registry.remove(last)
        waitFor("the mirror removes it again") { xbpOrNull(last) == null }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    /** The class of the state is internal in the platform. */
    @Suppress("UNCHECKED_CAST")
    private val debugger get() = XDebuggerManager.getInstance(project) as PersistentStateComponent<Any>

    /** The XBreakpoints as `workspace.xml` stores them. */
    protected fun storedXbps(): Element = XmlSerializer.serialize(debugger.state!!)

    /** Replaces all XBreakpoints by the [stored] ones, as the platform does when it reads the file. */
    protected fun loadXbps(stored: Element) =
        debugger.loadState(XmlSerializer.deserialize(stored.clone(), debugger.state!!.javaClass))

    protected fun waitFor(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 10)
}
