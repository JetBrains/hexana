package org.jetbrains.hexana.run

import org.jetbrains.hexana.run.FakeCdpSession.Companion.intAt
import org.jetbrains.hexana.run.FakeCdpSession.Companion.localValue
import org.jetbrains.hexana.run.FakeCdpSession.Companion.rawLocal

/** The locals of a function when only some of its variables have a location that Hexana reads. */
class CdpMixedLocalsTest : CdpSessionTestCase() {

    /** `count`, `total` and `step` have location lists. One of the unnamed locals may be such a variable. */
    fun testUnnamedLocalsStayNextToUnreadLocations() = attached("c-dwarf5-O2") {
        val expected = listOf("seed = ${localValue(0)}") + (1 until FakeCdpSession.LOCALS).map(::rawLocal)
        assertEquals(expected, it.framesAt("mix", 0x54).single().variableRows())
    }

    /**
     * The unnamed locals belong to the compiler and stay hidden. The debug info of `removed_by_linker` covers this address
     * too, its variables must not appear.
     */
    fun testOnlyVariablesOfAFunctionThatWasReadCompletely() = attached("c-dwarf4-O0") {
        assertEquals(inMemory("seed", "count", "total", "step"), it.framesAt("mix", 0xc8).single().variableRows())
    }

    /** The same for the first real function. */
    fun testVariablesOfAFunctionUnderARemovedOne() = attached("c-dwarf4-O0") {
        assertEquals(inMemory("left", "right", "sum"), it.framesAt("add", 0x42).single().variableRows())
    }

    /** The variables lie one after the other below the address in local 4 plus 16. */
    private fun inMemory(vararg variables: String): List<String> =
        variables.mapIndexed { index, name -> "$name = ${intAt(localValue(4) + 12 - 4 * index)}" }
}
