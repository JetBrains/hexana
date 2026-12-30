package org.jetbrains.hexana.shared

import org.jetbrains.hexana.shared.HandMadeWasm.Function
import org.jetbrains.hexana.shared.HandMadeWasm.Sequence
import org.jetbrains.hexana.shared.HandMadeWasm.Variable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * Debug info of functions that the linker removed stays in the module and must not be used in a session.
 *
 * The two real functions have their bodies at 2..41 and 43..102, counted from the content of the code section.
 */
class RemovedCodeTest {
    private val bodySizes = listOf(40, 60)
    private val firstReal = Sequence(2, 2L to 10, 20L to 11)
    private val secondReal = Sequence(43, 43L to 20, 70L to 21)

    // Line rows

    @Test
    fun `rows at the placeholder 0xFFFFFFFF are not used`() {
        val removed = Sequence(0xFFFFFFFF, 0xFFFFFFFF to 90, 0xFFFFFFFF + 5 to 91, 0xFFFFFFFF + 50 to 92)

        assertRealLines(listOf(removed, firstReal, secondReal))
    }

    @Test
    fun `rows that start at 0 and reach real functions are not used`() {
        val removed = Sequence(0, 0L to 90, 5L to 91, 30L to 92, 60L to 93)

        assertRealLines(listOf(removed, firstReal, secondReal))
    }

    @Test
    fun `one sequence for the module that sets address 0 is used if its first row is in a function`() {
        assertRealLines(listOf(Sequence(0, 2L to 10, 20L to 11, 43L to 20, 70L to 21)))
    }

    @Test
    fun `a row outside of every function is not used`() {
        // 42 is the size field in front of the second function.
        val session = Session(lineTables = listOf(listOf(Sequence(2, 2L to 10, 20L to 11, 42L to 77))))

        assertEquals(11, session.lineAt(41))
        assertNotEquals(77, session.lineAt(42))
        assertNotEquals(77, session.lineAt(50))
    }

    /** The table of the unit comes first and has only the removed row at 43. The real row is in a table without a unit. */
    @Test
    fun `a removed row does not push out a real row at the same offset`() {
        val removed = Sequence(0, 0L to 90, 43L to 91)
        val session = Session(lineTables = listOf(listOf(removed, firstReal), listOf(secondReal)))

        assertEquals(20, session.lineAt(43))
        assertEquals(20, session.lineAt(69))
        assertEquals(21, session.lineAt(70))
    }

    @Test
    fun `without a code section all rows are used`() {
        val session = Session(bodySizes = null, lineTables = listOf(listOf(Sequence(0, 0L to 5, 9L to 6))))

        assertEquals(5, session.lineAt(3))
        assertEquals(6, session.lineAt(9))
    }

    // Functions

    @Test
    fun `each real function keeps its breakpoint offset with the placeholder 0`() = assertTwoOffsets(removedStart = 0)

    @Test
    fun `each real function keeps its breakpoint offset with the placeholder 0xFFFFFFFF`() = assertTwoOffsets(removedStart = 0xFFFFFFFF)

    @Test
    fun `a real function wins over a removed one of the same name`() {
        for (placeholder in listOf(0L, 0xFFFFFFFF)) {
            val removed = Function("same", placeholder, 200, listOf(Variable("ghost", 0), Variable("ghost_too", 1)))
            val session = Session(functions = listOf(removed, Function("same", 2, 40, listOf(Variable("value", 0)))))

            assertEquals(mapOf(0L to "value"), session.resolver.wasmLocalNames("same"), "$placeholder")
            assertEquals(mapOf(0L to "value"), session.resolver.wasmLocalNames("same", session.codeStart + 10uL), "$placeholder")
        }
    }

    @Test
    fun `a removed function does not exist for lookups by name`() {
        for (placeholder in listOf(0L, 0xFFFFFFFF)) {
            val removed = Function("removed", placeholder, 200, listOf(Variable("ghost", 0)))
            val session = Session(functions = listOf(removed, Function("real", 2, 40, listOf(Variable("value", 0)))))

            assertFalse(session.resolver.hasDwarfSubprogram("removed"), "$placeholder")
            assertEquals(emptyMap(), session.resolver.wasmLocalNames("removed"), "$placeholder")
        }
    }

    @Test
    fun `an unread variable of a removed function does not count for a real one`() {
        for (placeholder in listOf(0L, 0xFFFFFFFF)) {
            for (removedName in listOf("removed", "real")) {
                val removed = Function(removedName, placeholder, 200, listOf(Variable("ghost", null)))
                val session = Session(functions = listOf(removed, Function("real", 2, 40, listOf(Variable("value", 0)))))

                assertFalse(session.resolver.hasUnreadVariables("real", session.codeStart + 10uL), "$removedName at $placeholder")
                assertFalse(session.resolver.hasUnreadVariables("real"), "$removedName at $placeholder")
            }
        }
    }

    private fun assertRealLines(sequences: List<Sequence>) {
        val session = Session(lineTables = listOf(sequences))

        val lines = listOf(2, 19, 20, 41, 43, 69, 70, 102).associateWith { session.lineAt(it) }
        assertEquals(mapOf(2 to 10, 19 to 10, 20 to 11, 41 to 11, 43 to 20, 69 to 20, 70 to 21, 102 to 21), lines.mapValues { it.value })
    }

    /** Line 15 is compiled into both real functions. The range of the removed function covers both. */
    private fun assertTwoOffsets(removedStart: Long) {
        val session = Session(
            functions = listOf(
                Function("removed", removedStart, 200, emptyList()),
                Function("first", 2, 40, emptyList()),
                Function("second", 43, 60, emptyList()),
            ),
            lineTables = listOf(listOf(Sequence(2, 2L to 10, 25L to 15), Sequence(43, 43L to 20, 80L to 15))),
        )

        val offsets = session.resolver.sourceToAllWasmOffsets("hand.c", 14).map { (it - session.codeStart).toInt() }
        assertEquals(listOf(25, 80), offsets.sorted())
    }

    private inner class Session(
        bodySizes: List<Int>? = this@RemovedCodeTest.bodySizes,
        functions: List<Function> = emptyList(),
        lineTables: List<List<Sequence>> = listOf(listOf(firstReal, secondReal)),
    ) {
        private val module = HandMadeWasm(bodySizes, functions, lineTables)
        val codeStart = module.codeStart
        val resolver = assertNotNull(CdpSourceLocationResolver.create(module.bytes), "no resolver")

        fun lineAt(address: Int): Int? = resolver.wasmOffsetToSource(codeStart + address.toUInt())?.line
    }
}
