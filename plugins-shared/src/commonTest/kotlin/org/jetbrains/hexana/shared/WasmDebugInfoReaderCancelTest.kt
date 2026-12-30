package org.jetbrains.hexana.shared

import org.jetbrains.hexana.shared.HandMadeWasm.Function
import org.jetbrains.hexana.shared.HandMadeWasm.Variable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** A cancel in the middle of a large unit ends the read. It is not taken for a damaged unit. */
class WasmDebugInfoReaderCancelTest {
    private class Cancelled : RuntimeException()

    private val variables = List(3_000) { Variable("value", 0) }

    @Test
    fun `cancel leaves one function with many variables`() =
        assertCancelLeaves(listOf(Function("real", 2, 40, variables)))

    @Test
    fun `cancel leaves one unit with many functions`() =
        assertCancelLeaves(List(3_000) { Function("real", 2, 40, emptyList()) })

    private fun assertCancelLeaves(functions: List<Function>) {
        val module = HandMadeWasm(bodySizes = listOf(40), functions = functions, lineTables = emptyList())
        var checks = 0
        var cancelAt = Int.MAX_VALUE
        val reader = assertNotNull(WasmDebugInfoReader.open(module.bytes) { if (++checks == cancelAt) throw Cancelled() })

        // The first check comes before the unit is read, the second one while it is read.
        checks = 0
        cancelAt = 2
        assertFailsWith<Cancelled> { reader.readSubprograms() }

        assertEquals(2, checks)
        assertEquals(emptySet(), reader.missing)
    }
}
