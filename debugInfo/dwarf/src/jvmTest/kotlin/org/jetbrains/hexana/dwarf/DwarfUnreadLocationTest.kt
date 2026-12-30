package org.jetbrains.hexana.dwarf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Locations that Hexana does not read: the variable says so instead of having a wrong location or none without a reason. */
class DwarfUnreadLocationTest {
    private val optimized = WasmDwarfModule(WasmDwarfFixtures.bytes("c-dwarf5-O2"))

    @Test
    fun `a variable in a location list has no location and is marked`() {
        val facts = WasmDwarfFixtures.expected("c-dwarf5-O2").filter { it.kind == "variable" }
        val variables = optimized.linkedFunctions().flatMap { function -> function.variables.map { function.name to it } }
            .filter { !it.second.fromInlinedCall }

        val expected = facts.map { Triple(it.function, it.name, it.value == "unread") }
        assertTrue(expected.any { it.third } && expected.any { !it.third })
        val actual = variables.map { (function, it) -> Triple(function, it.name, it.locationUnread) }
        assertEquals(expected.sortedBy { "$it" }, actual.sortedBy { "$it" })
        for ((function, variable) in variables) {
            assertEquals(variable.locationUnread, variable.location == null, "$function: ${variable.name}")
            assertEquals(emptyList(), variable.locationList, "$function: ${variable.name}")
        }
    }

    @Test
    fun `variables of inlined calls are marked`() {
        for (fixture in listOf("c-dwarf5-O0", "c-dwarf5-O2", "c-dwarf4-O0")) {
            val expected = WasmDwarfFixtures.expected(fixture).filter { it.kind == "inlined-variable" }
                .map { "${it.function.substringBefore('/')} ${it.name}" }

            val marked = WasmDwarfModule(WasmDwarfFixtures.bytes(fixture)).linkedFunctions()
                .flatMap { function -> function.variables.filter { it.fromInlinedCall }.map { "${function.name} ${it.name}" } }

            assertTrue(expected.isNotEmpty())
            assertEquals(expected.sorted(), marked.sorted(), fixture)
        }
    }

    @Test
    fun `a location that was read or was never written is not marked`() {
        val module = functionWith(frameBase = { uleb(3).raw(byteArrayOf(0xed.toByte(), 0, 4)) }, frameBaseForm = 0x18)

        val (variable, withoutLocation) = variablesOf(module)

        assertEquals("fbreg+12", variable.location.asFact())
        assertEquals(false, variable.locationUnread)
        assertNull(withoutLocation.location)
        assertEquals(false, withoutLocation.locationUnread)
    }

    @Test
    fun `an unread frame base makes the locations relative to it unread`() {
        val module = functionWith(frameBase = { uleb(0) }, frameBaseForm = 0x22)

        val (variable, withoutLocation) = variablesOf(module)

        assertNull(variable.location)
        assertEquals(true, variable.locationUnread)
        assertEquals(false, withoutLocation.locationUnread)
    }

    private fun variablesOf(module: HandMadeDwarf): List<DwarfVariableInfo> =
        with(DwarfVariableInfoExtractor(module)) { module.buffer.extractSubprograms() }.single().variables

    /** `f` with the parameter `a` at the frame base plus 12 and the parameter `b` without a location. */
    private fun functionWith(frameBase: DwarfBytes.() -> Unit, frameBaseForm: Int): HandMadeDwarf = handMadeDwarf(
        ".debug_abbrev" to dwarfBytes {
            abbreviation(1, 0x11, true)
            abbreviation(2, 0x2e, true, 0x03 to 0x08, 0x11 to 0x01, 0x12 to 0x06, 0x40 to frameBaseForm)
            abbreviation(3, 0x05, false, 0x03 to 0x08, 0x02 to 0x18)
            abbreviation(4, 0x05, false, 0x03 to 0x08)
            u1(0)
        },
        ".debug_info" to dwarfBytes {
            unit(5) {
                u1(1)
                u1(2).string("f").u4(0x10).u4(0x20)
                frameBase()
                u1(3).string("a").uleb(2).raw(byteArrayOf(0x91.toByte(), 12))
                u1(4).string("b")
                u1(0)
                u1(0)
            }
        },
    )
}
