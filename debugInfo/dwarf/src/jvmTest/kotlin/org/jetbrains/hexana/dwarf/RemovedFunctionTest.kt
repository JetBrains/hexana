package org.jetbrains.hexana.dwarf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `removed_by_linker` stands before `add`, and its range covers `add` with both placeholder addresses. */
class RemovedFunctionTest {

    @Test
    fun `an address gives the variables of its own function in DWARF 5`() = assertOwnVariables("c-dwarf5-O0")

    @Test
    fun `an address gives the variables of its own function in DWARF 4`() = assertOwnVariables("c-dwarf4-O0")

    @Test
    fun `an address gives the variables of its own function with the placeholder 0`() =
        assertOwnVariables("broken/removed-at-zero", factsOf = "c-dwarf5-O0")

    private fun assertOwnVariables(fixture: String, factsOf: String = fixture) {
        val module = WasmDwarfModule(WasmDwarfFixtures.bytes(fixture))
        val facts = WasmDwarfFixtures.expected(factsOf)
        val functions = facts.filter { it.kind == "function" && it.value != "removed" }
        assertTrue(functions.any { it.function == "add" })

        for (function in functions) {
            val (start, end) = function.value.substringBefore(' ').split('-').map { it.removePrefix("0x").toInt(16) }
            val expected = facts.filter { it.function.substringBefore('/') == function.function && "variable" in it.kind }
                .map { "${it.name} ${it.value}" }.sorted()
            for (offset in listOf(start, (start + end) / 2, end - 1)) {
                val found = with(DwarfVariableInfoExtractor(module.accessor)) { module.buffer.extractVariablesAtOffset(offset) }

                assertEquals(expected, found.map { "${it.name} ${it.location.asFact()}" }.sorted(), "${function.function} at $offset")
            }
        }
    }
}
