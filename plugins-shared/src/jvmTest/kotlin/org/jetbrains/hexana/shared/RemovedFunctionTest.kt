package org.jetbrains.hexana.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `removed_by_linker` stands before `add`, and its range covers `add` with both placeholder addresses. */
class RemovedFunctionTest {

    @Test
    fun `functions show their own data in DWARF 5`() = assertOwnData("c-dwarf5-O0")

    @Test
    fun `functions show their own data in DWARF 4`() = assertOwnData("c-dwarf4-O0")

    @Test
    fun `functions show their own data with the placeholder 0`() = assertOwnData("broken/removed-at-zero", factsOf = "c-dwarf5-O0")

    @Test
    fun `functions without unread variables are recognized`() {
        for (module in listOf("c-dwarf5-O0", "c-dwarf4-O0", "broken/removed-at-zero")) {
            val bytes = WasmDebugFixtures.bytes(module)
            val resolver = assertNotNull(CdpSourceLocationResolver.create(bytes), module)
            for (function in WasmDebugFixtures.functions(module.takeUnless { "/" in it } ?: "c-dwarf5-O0")) {
                val address = WasmDebugFixtures.codeStart(bytes) + function.middle
                assertFalse(resolver.hasUnreadVariables(function.name, address), "${function.name} in $module")
                assertFalse(resolver.hasUnreadVariables(function.name), "${function.name} in $module")
            }
        }
    }

    private fun assertOwnData(module: String, factsOf: String = module) {
        val bytes = WasmDebugFixtures.bytes(module)
        val codeStart = WasmDebugFixtures.codeStart(bytes)
        val resolver = assertNotNull(CdpSourceLocationResolver.create(bytes))
        val facts = WasmDebugFixtures.facts(factsOf)
        val lineInDump = WasmDebugFixtures.lineInDump(factsOf)
        val functions = WasmDebugFixtures.functions(factsOf)
        assertTrue(functions.any { it.name == "add" })

        for (function in functions) {
            // These variables all live in memory, so the locals get the names by position, parameters first.
            val names = facts.filter { it.kind == "variable" && it.function == function.name }
                .mapIndexed { index, fact -> index.toLong() to fact.name }.toMap()
            assertEquals(names, resolver.wasmLocalNames(function.name), function.name)

            for (offset in listOf(function.start, function.middle, function.end - 1uL)) {
                val address = codeStart + offset
                val place = "${function.name} at $offset"
                assertEquals(facts.memoryVariablesOf(function.name), resolver.memoryVariablesAt(address).asFacts(), place)
                assertEquals(names, resolver.wasmLocalNames(function.name, address), place)
                assertEquals(lineInDump(offset), resolver.wasmOffsetToSource(address)?.line, place)
            }
        }
        assertFalse(resolver.hasDwarfSubprogram("removed_by_linker"))
        assertEquals(emptyMap(), resolver.wasmLocalNames("removed_by_linker"))
    }
}
