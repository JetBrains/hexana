package org.jetbrains.hexana.run

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.shared.CdpSourceLocationResolver

/** Cancel in the progress dialog ends the read of the debug info. It is not taken for debug info that cannot be read. */
class DebugInfoCancelTest : UsefulTestCase() {

    private val module get() = WasmDebugFixtures.bytes("c-dwarf5-two-units")

    fun testVariables() = assertCancelled { check -> WasmDwarfVariableResolver.load(module, check) }

    fun testSourcePositions() = assertCancelled { check -> CdpSourceLocationResolver.load(module, check) }

    private fun assertCancelled(load: (checkCancelled: () -> Unit) -> Unit) {
        val cancel = object : ProcessCanceledException() {}
        var calls = 0
        val thrown = runCatching {
            load {
                calls++
                throw cancel
            }
        }.exceptionOrNull()
        // A supported IDE may need the exception wrapped to pass the readers. The runner unwraps it.
        assertSame("left the read: $thrown", cancel, generateSequence(thrown) { it.cause }.lastOrNull())
        assertEquals("the read ends at once", 1, calls)
    }
}
