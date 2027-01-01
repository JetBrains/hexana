package org.jetbrains.hexana.breakpoints

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.shared.BinaryAnchor
import org.jetbrains.hexana.shared.BinaryBreakpoint
import org.jetbrains.hexana.shared.BinaryIdentity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Two threads change the same breakpoint, and [MirrorSyncLogic] makes both stores equal again. The orders of the events are
 * fixed by the callbacks, so nothing here depends on timing. The test thread plays the EDT.
 */
class MirrorSyncRaceTest : UsefulTestCase() {

    @Volatile
    private var registry = true

    @Volatile
    private var xbp = true

    private val requestedSyncs = AtomicInteger()
    private var beforeMirrorSet: () -> Unit = {}
    private var beforeRegistrySet: () -> Unit = {}

    private val logic = MirrorSyncLogic(
        onCreate = {},
        onRemove = {},
        onSetEnabled = { _, enabled ->
            takeHook(beforeRegistrySet) { beforeRegistrySet = {} }
            registry = enabled
        },
        onMirrorEnabled = { _, enabled ->
            takeHook(beforeMirrorSet) { beforeMirrorSet = {} }
            setXbp(enabled)
        },
        onSyncNeeded = { requestedSyncs.incrementAndGet() },
    )

    /** The sync is about to set the old value when the user changes the XBreakpoint on another thread. */
    fun testChangeWhileTheSyncSetsTheSameBreakpoint() {
        logic.seedMirrored(listOf(ID))
        beforeMirrorSet = { onOtherThread { setXbp(false) } }

        sync()
        runRequestedSyncs()

        assertEquals("registry", false, registry)
        assertEquals("XBreakpoint", false, xbp)
    }

    /** The listener has read "off" on another thread, and the user enables the breakpoint before "off" is in the registry. */
    fun testListenerWritesAValueThatIsNoLongerCurrent() {
        sync()
        val listenerHasRead = CountDownLatch(1)
        val userIsDone = CountDownLatch(1)
        beforeRegistrySet = {
            listenerHasRead.countDown()
            userIsDone.await()
        }
        val other = thread(isDaemon = true) { setXbp(false) }
        listenerHasRead.await()
        setXbp(true)
        userIsDone.countDown()
        other.join()

        runRequestedSyncs()

        assertEquals("both stores are equal", registry, xbp)
    }

    /** The registry ends with the value of the last sync, so its flow would start none. */
    fun testEveryUserChangeAsksForASync() {
        sync()
        setXbp(false)
        setXbp(true)
        assertEquals(2, requestedSyncs.get())
        runRequestedSyncs()
        assertEquals("a sync asks for no other one", 0, requestedSyncs.get())
    }

    /** Like the platform: an event on the thread of the change, and none for an equal value. */
    private fun setXbp(enabled: Boolean) {
        if (xbp == enabled) return
        xbp = enabled
        logic.onXbpEnabledChanged(ID, enabled)
    }

    private fun sync() = logic.onRegistryUpdate(listOf(BREAKPOINT.copy(enabled = registry)))

    private fun runRequestedSyncs() {
        assertTrue("a sync follows", requestedSyncs.get() > 0)
        repeat(requestedSyncs.getAndSet(0)) { sync() }
    }

    private fun onOtherThread(change: () -> Unit) = thread(isDaemon = true) { change() }.join()

    private fun takeHook(hook: () -> Unit, clear: () -> Unit) {
        clear()
        hook()
    }

    private companion object {
        const val ID = "bp-1"
        val BREAKPOINT = BinaryBreakpoint(
            id = ID,
            identity = BinaryIdentity(contentSha256 = "aa", elfBuildId = null),
            anchor = BinaryAnchor.Wasm(funcIdx = 0, byteOffset = 10L, funcName = null, instrOrdinal = 0),
            enabled = true,
            rehomed = false,
            stale = false,
            filePath = null,
        )
    }
}
