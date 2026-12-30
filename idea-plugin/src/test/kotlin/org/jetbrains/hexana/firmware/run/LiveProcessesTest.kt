package org.jetbrains.hexana.firmware.run

import com.intellij.execution.process.ProcessHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream

class LiveProcessesTest {
    private val processes = LiveProcesses()

    @Test
    fun destroyAllEndsEveryRunningHandler() {
        val first = FakeHandler()
        val second = FakeHandler()
        processes.add(first)
        processes.add(second)

        processes.destroyAll()

        assertEquals(1, first.destroyCalls)
        assertEquals(1, second.destroyCalls)
        assertTrue(first.isProcessTerminated)
        assertTrue(second.isProcessTerminated)
    }

    @Test
    fun destroyAllSkipsAFinishedHandler() {
        val finished = FakeHandler()
        processes.add(finished)
        finished.end()

        processes.destroyAll()

        assertEquals(0, finished.destroyCalls)
    }

    @Test
    fun destroyAllSkipsARemovedHandler() {
        val removed = FakeHandler()
        processes.add(removed)
        processes.remove(removed)

        processes.destroyAll()

        assertEquals(0, removed.destroyCalls)
    }

    @Test
    fun oneFailingHandlerDoesNotStopTheRest() {
        // The failing handler is neither first nor last, so the order of the set does not matter.
        val handlers = listOf(FakeHandler(), FakeHandler(fails = true), FakeHandler())
        handlers.forEach(processes::add)

        processes.destroyAll()

        assertEquals(listOf(1, 1, 1), handlers.map { it.destroyCalls })
    }

    @Test
    fun everyHandlerIsTriedWhenAllFail() {
        val handlers = List(3) { FakeHandler(fails = true) }
        handlers.forEach(processes::add)

        processes.destroyAll()

        assertEquals(listOf(1, 1, 1), handlers.map { it.destroyCalls })
    }

    @Test
    fun handlerAddedAfterDestroyAllIsDestroyedAtOnce() {
        processes.destroyAll()
        val late = FakeHandler()

        processes.add(late)

        assertEquals(1, late.destroyCalls)
        assertFalse(late in processes)
    }

    @Test
    fun registerNoOrphanKeepsARunningHandler() {
        val handler = FakeHandler()

        registerNoOrphan(handler, processes)

        assertTrue(handler in processes)
        processes.destroyAll()
        assertEquals(1, handler.destroyCalls)
    }

    @Test
    fun registerNoOrphanForgetsAHandlerThatEnded() {
        val handler = FakeHandler()
        registerNoOrphan(handler, processes)

        handler.end()

        assertFalse(handler in processes)
    }

    private class FakeHandler(private val fails: Boolean = false) : ProcessHandler() {
        var destroyCalls = 0
            private set

        init {
            startNotify()
        }

        fun end() = notifyProcessTerminated(0)

        override fun destroyProcess() {
            destroyCalls++
            if (fails) throw IllegalStateException("cannot be destroyed")
            super.destroyProcess()
        }

        override fun destroyProcessImpl() = notifyProcessTerminated(0)
        override fun detachProcessImpl() = notifyProcessDetached()
        override fun detachIsDefault() = false
        override fun getProcessInput(): OutputStream? = null
    }
}
