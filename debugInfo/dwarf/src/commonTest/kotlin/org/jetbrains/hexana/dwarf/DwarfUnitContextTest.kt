package org.jetbrains.hexana.dwarf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val COMPILE_UNIT = 0x11
private const val SUBPROGRAM = 0x2e
private const val PARAMETER = 0x05
private const val BASE_TYPE = 0x24

private const val LOCATION = 0x02
private const val NAME = 0x03
private const val LOW_PC = 0x11
private const val HIGH_PC = 0x12
private const val ABSTRACT_ORIGIN = 0x31
private const val SPECIFICATION = 0x47
private const val TYPE = 0x49
private const val STR_OFFSETS_BASE = 0x72
private const val ADDR_BASE = 0x73

private const val ADDR = 0x01
private const val DATA4 = 0x06
private const val UDATA = 0x0f
private const val REF_ADDR = 0x10
private const val REF4 = 0x13
private const val SEC_OFFSET = 0x17
private const val EXPRLOC = 0x18
private const val STRX1 = 0x25
private const val ADDRX1 = 0x29

class DwarfUnitContextTest {

    /** `wrong` stands where a reader without the right base, or without the table at all, would look. */
    private val strings = dwarfBytes { string("wrong").string("zero").string("one").string("two") }
    private val stringOffsets = listOf(6L, 11L, 15L)
    private val addresses = listOf(0x1111L, 0x2222L, 0x3333L)

    /** Entries before the base are readable as well, so a wrong base gives a wrong value and not an error. */
    private val entriesBeforeBase = 3

    private val indexForms = mapOf(
        "x1" to { bytes: DwarfBytes, index: Long -> bytes.fixed(index, 1) },
        "x2" to { bytes: DwarfBytes, index: Long -> bytes.fixed(index, 2) },
        "x3" to { bytes: DwarfBytes, index: Long -> bytes.fixed(index, 3) },
        "x4" to { bytes: DwarfBytes, index: Long -> bytes.fixed(index, 4) },
        "x" to { bytes: DwarfBytes, index: Long -> bytes.uleb(index) },
    )
    private val stringFormCodes = mapOf("x" to 0x1a, "x1" to 0x25, "x2" to 0x26, "x3" to 0x27, "x4" to 0x28)
    private val addressFormCodes = mapOf("x" to 0x1b, "x1" to 0x29, "x2" to 0x2a, "x3" to 0x2b, "x4" to 0x2c)

    /** One unit whose root has [attribute] in [form], followed by the bases, as clang orders them. */
    private fun rootWith(
        attribute: Int,
        form: Int,
        dwarf64: Boolean = false,
        addressSize: Int = 4,
        withBases: Boolean = true,
        sections: Set<String> = setOf(".debug_str", ".debug_str_offsets", ".debug_addr"),
        value: DwarfBytes.() -> Unit,
    ): HandMadeDwarf {
        val offsetSize = if (dwarf64) 8 else 4
        val all = mapOf(
            ".debug_abbrev" to dwarfBytes {
                if (withBases) {
                    abbreviation(
                        1, COMPILE_UNIT, false, attribute to form, STR_OFFSETS_BASE to SEC_OFFSET, ADDR_BASE to SEC_OFFSET,
                    )
                } else {
                    abbreviation(1, COMPILE_UNIT, false, attribute to form)
                }
                u1(0)
            },
            ".debug_info" to dwarfBytes {
                unit(version = 5, dwarf64, addressSize) {
                    u1(1)
                    value()
                    if (withBases) {
                        fixed((entriesBeforeBase * offsetSize).toLong(), offsetSize)
                        fixed((entriesBeforeBase * addressSize).toLong(), offsetSize)
                    }
                }
            },
            ".debug_str" to strings,
            ".debug_str_offsets" to dwarfBytes {
                repeat(entriesBeforeBase) { fixed(0, offsetSize) }
                stringOffsets.forEach { fixed(it, offsetSize) }
            },
            ".debug_addr" to dwarfBytes {
                repeat(entriesBeforeBase) { fixed(0x9999, addressSize) }
                addresses.forEach { fixed(it, addressSize) }
            },
        )
        return HandMadeDwarf(all.filterKeys { it == ".debug_abbrev" || it == ".debug_info" || it in sections })
    }

    private fun HandMadeDwarf.context() = DwarfUnitContext(units().single(), this)

    private fun HandMadeDwarf.root() = units().single().children.single()

    private fun HandMadeDwarf.string(context: DwarfUnitContext = context()): String? =
        with(context) { buffer.string(root().attributes.first()) }

    private fun HandMadeDwarf.address(context: DwarfUnitContext = context()): ULong? =
        with(context) { buffer.address(root().attributes.first()) }

    @Test
    fun `every string index form uses the base of the unit`() {
        for (dwarf64 in listOf(false, true)) {
            val names = indexForms.mapValues { (name, write) ->
                rootWith(NAME, stringFormCodes.getValue(name), dwarf64) { write(this, 2) }.string()
            }

            assertEquals(indexForms.mapValues { "two" }, names, "64-bit form: $dwarf64")
        }
    }

    @Test
    fun `strings that are stored directly or by offset`() {
        assertEquals("here", rootWith(NAME, 0x08) { string("here") }.string())
        assertEquals("one", rootWith(NAME, 0x0e) { u4(11) }.string())
        assertNull(rootWith(NAME, 0x1d) { u4(11) }.string(), "strp_sup points into another file")
    }

    @Test
    fun `every address index form uses the base of the unit`() {
        for (dwarf64 in listOf(false, true)) {
            for (addressSize in listOf(4, 8)) {
                val found = indexForms.mapValues { (name, write) ->
                    rootWith(LOW_PC, addressFormCodes.getValue(name), dwarf64, addressSize) { write(this, 1) }.address()
                }

                assertEquals(indexForms.mapValues { 0x2222uL }, found, "64-bit form: $dwarf64, address size $addressSize")
            }
        }
    }

    @Test
    fun `address that is stored directly, and by index of an expression`() {
        val dwarf = rootWith(LOW_PC, ADDR) { u4(0x1234) }

        assertEquals(0x1234uL, dwarf.address())
        assertEquals(0x3333uL, with(dwarf.context()) { dwarf.buffer.addressAt(2u) })
        assertNull(with(dwarf.context()) { dwarf.buffer.addressAt(3u) })
    }

    @Test
    fun `index without a base is not resolved`() {
        val string = rootWith(NAME, STRX1, withBases = false) { u1(1) }
        val address = rootWith(LOW_PC, ADDRX1, withBases = false) { u1(1) }

        assertUnresolved(string) { string.string(it) }
        assertUnresolved(address) { address.address(it) }
    }

    @Test
    fun `index without its section is not resolved`() {
        val withoutOffsets = rootWith(NAME, STRX1, sections = setOf(".debug_str", ".debug_addr")) { u1(1) }
        val withoutAddresses = rootWith(LOW_PC, ADDRX1, sections = setOf(".debug_str", ".debug_str_offsets")) { u1(1) }

        assertUnresolved(withoutOffsets) { withoutOffsets.string(it) }
        assertUnresolved(withoutAddresses) { withoutAddresses.address(it) }
    }

    @Test
    fun `index out of range is not resolved`() {
        for (index in listOf(3L, 0x10000L, 0x7fffffffL, 0xffffffffL)) {
            val string = rootWith(NAME, stringFormCodes.getValue("x4")) { u4(index) }
            val address = rootWith(LOW_PC, addressFormCodes.getValue("x4")) { u4(index) }

            assertUnresolved(string) { string.string(it) }
            assertUnresolved(address) { address.address(it) }
        }
    }

    private fun assertUnresolved(dwarf: HandMadeDwarf, read: (DwarfUnitContext) -> Any?) {
        val context = dwarf.context()
        assertEquals(0, context.unresolvedIndexes)
        assertNull(read(context))
        assertEquals(1, context.unresolvedIndexes)
    }

    @Test
    fun `table of string offsets checks its bounds`() {
        val dwarf = handMadeDwarf(".debug_str_offsets" to dwarfBytes { u4(0x10).u4(0x20).u4(0x30) })
        val section = dwarf.debugStrOffsetsSection()!!
        fun at(base: ULong, index: ULong) = with(section) { dwarf.buffer.offsetAt(base, index, 4) }

        assertEquals(0x20uL, at(4u, 0u))
        assertEquals(0x30uL, at(4u, 1u))
        assertNull(at(4u, 2u))
        assertNull(at(10u, 0u), "the entry would end after the section")
        assertNull(at(0x7ffffff0u, 1u))
        assertNull(at(4u, ULong.MAX_VALUE))
    }

    @Test
    fun `references are positions in the buffer`() {
        val inUnit = mapOf<Int, DwarfBytes.() -> Unit>(
            0x11 to { u1(0x20) }, 0x12 to { u2(0x20) }, REF4 to { u4(0x20) }, 0x14 to { fixed(0x20, 8) }, 0x15 to { uleb(0x20) },
        )
        for ((form, value) in inUnit) {
            val dwarf = inSecondUnit(form, value)
            val unit = dwarf.units()[1]
            assertEquals(unit.offset + 0x20, DwarfUnitContext(unit, dwarf).reference(unit.children.single().attributes.single()))
        }

        val fromSection = inSecondUnit(REF_ADDR) { u4(0x20) }
        val unit = fromSection.units()[1]
        assertEquals(
            fromSection.offsetOf(".debug_info") + 0x20,
            DwarfUnitContext(unit, fromSection).reference(unit.children.single().attributes.single()),
        )
    }

    @Test
    fun `references out of the section are null`() {
        val outside = mapOf<Int, DwarfBytes.() -> Unit>(
            0x20 to { fixed(0x20, 8) }, 0x1c to { u4(0x20) }, 0x24 to { fixed(0x20, 8) },
        )
        for ((form, value) in outside) {
            val dwarf = inSecondUnit(form, value)
            val unit = dwarf.units()[1]
            assertNull(DwarfUnitContext(unit, dwarf).reference(unit.children.single().attributes.single()), "form $form")
        }
    }

    private fun inSecondUnit(form: Int, value: DwarfBytes.() -> Unit) = handMadeDwarf(
        ".debug_abbrev" to dwarfBytes {
            abbreviation(1, COMPILE_UNIT, false, TYPE to form)
            abbreviation(2, COMPILE_UNIT, false)
            u1(0)
        },
        ".debug_info" to dwarfBytes {
            unit(version = 5) { u1(2) }
            unit(version = 5) {
                u1(1)
                value()
            }
        },
    )

    @Test
    fun `end of a range is an address or a size, depending on the form`() {
        assertEquals(DwarfPcRange(0x2222u, 0x3333u), range(ADDRX1 to { u1(1) }, ADDRX1 to { u1(2) }))
        assertEquals(DwarfPcRange(0x2222u, 0x4000u), range(ADDRX1 to { u1(1) }, ADDR to { u4(0x4000) }))
        assertEquals(DwarfPcRange(0x2222u, 0x2232u), range(ADDRX1 to { u1(1) }, DATA4 to { u4(0x10) }))
        assertEquals(DwarfPcRange(0x100u, 0x110u), range(ADDR to { u4(0x100) }, UDATA to { uleb(0x10) }))
        assertNull(range(ADDRX1 to { u1(9) }, DATA4 to { u4(0x10) }), "the start is not known")
    }

    private fun range(low: Pair<Int, DwarfBytes.() -> Unit>, high: Pair<Int, DwarfBytes.() -> Unit>): DwarfPcRange? {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to dwarfBytes {
                abbreviation(1, COMPILE_UNIT, false, LOW_PC to low.first, HIGH_PC to high.first, ADDR_BASE to SEC_OFFSET)
                u1(0)
            },
            ".debug_info" to dwarfBytes {
                unit(version = 5) {
                    u1(1)
                    low.second(this)
                    high.second(this)
                    u4(8)
                }
            },
            ".debug_addr" to dwarfBytes {
                repeat(2) { u4(0x9999) }
                addresses.forEach { u4(it) }
            },
        )
        return with(dwarf.context()) { dwarf.buffer.pcRange(dwarf.root()) }
    }

    @Test
    fun `placeholders of removed code`() {
        assertTrue(isRemovedLowPc(0xffffffffu.toInt()))
        assertTrue(isRemovedLowPc(0))
        assertEquals(false, isRemovedLowPc(1))
    }

    /**
     * Unit 1 declares a function; unit 2 holds its code and refers to it. Each unit has its own table of names, so a name
     * that is read with the table of the wrong unit is another name.
     */
    @Test
    fun `name and type come from an origin in another unit, locations do not`() {
        val (dwarf, places) = twoUnits()
        val function = with(DwarfVariableInfoExtractor(dwarf)) { dwarf.buffer.extractSubprograms() }
            .single { it.lowPc == 0x10 }

        assertEquals("declared", function.name)
        val (inherited, own) = function.variables
        assertEquals("parameter", inherited.name)
        assertEquals(null, inherited.location)
        assertEquals(dwarf.offsetOf(".debug_info") + places.getValue("type"), function.cuOffset!! + inherited.typeOffset!!)
        assertEquals("own name", own.name, "an attribute of the entry itself wins")
        assertEquals(dwarf.offsetOf(".debug_info") + places.getValue("type"), function.cuOffset!! + own.typeOffset!!)
    }

    private fun twoUnits(): Pair<HandMadeDwarf, Map<String, Int>> {
        val names = listOf("declared", "parameter", "int", "own name")
        val places = mutableMapOf<String, Int>()
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to dwarfBytes {
                abbreviation(1, COMPILE_UNIT, true, STR_OFFSETS_BASE to SEC_OFFSET)
                abbreviation(2, SUBPROGRAM, true, NAME to STRX1)
                abbreviation(3, PARAMETER, false, NAME to STRX1, TYPE to REF4, LOCATION to EXPRLOC)
                abbreviation(4, BASE_TYPE, false, NAME to STRX1)
                abbreviation(5, SUBPROGRAM, true, SPECIFICATION to REF_ADDR, LOW_PC to ADDR, HIGH_PC to DATA4)
                abbreviation(6, PARAMETER, false, ABSTRACT_ORIGIN to REF_ADDR)
                abbreviation(7, PARAMETER, false, ABSTRACT_ORIGIN to REF_ADDR, NAME to STRX1, TYPE to REF_ADDR)
                u1(0)
            },
            ".debug_info" to dwarfBytes {
                unit(version = 5) {
                    fun mark(name: String) { places[name] = size + 4 } // 4: the length field in front of this body
                    u1(1).u4(8)
                    mark("type")
                    u1(4).u1(2)
                    mark("function")
                    u1(2).u1(0)
                    mark("parameter")
                    u1(3).u1(1).u4(places.getValue("type").toLong()).u1(2).u1(0x91).u1(4)
                    u1(0).u1(0)
                }
                unit(version = 5) {
                    u1(1).u4(8 + 4 * 4 + 8)
                    u1(5).u4(places.getValue("function").toLong()).u4(0x10).u4(0x20)
                    u1(6).u4(places.getValue("parameter").toLong())
                    u1(7).u4(places.getValue("parameter").toLong()).u1(3).u4(places.getValue("type").toLong())
                    u1(0).u1(0)
                }
            },
            ".debug_str" to dwarfBytes {
                string("another")
                names.forEach { string(it) }
            },
            ".debug_str_offsets" to dwarfBytes {
                val offsets = names.runningFold("another".length + 1) { offset, name -> offset + name.length + 1 }.dropLast(1)
                repeat(2) { u4(0) }
                offsets.dropLast(1).forEach { u4(it.toLong()) }
                repeat(1 + 2) { u4(0) }
                repeat(3) { u4(0) }
                u4(offsets.last().toLong())
            },
        )
        return dwarf to places
    }

    /** Every function refers to the next one, only the last has a name. Following each chain to its end would never be done. */
    @Test
    fun `long chain of origins is followed for a few steps only`() {
        val count = 20_000
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to dwarfBytes {
                abbreviation(1, COMPILE_UNIT, true)
                abbreviation(2, SUBPROGRAM, false, ABSTRACT_ORIGIN to REF4)
                abbreviation(3, SUBPROGRAM, false, NAME to 0x08)
                u1(0)
            },
            ".debug_info" to dwarfBytes {
                unit(version = 5) {
                    u1(1)
                    repeat(count - 1) { u1(2).u4((size + 4 + 4).toLong()) }
                    u1(3).string("end")
                    u1(0)
                }
            },
        )

        val functions = with(DwarfVariableInfoExtractor(dwarf)) { dwarf.buffer.extractSubprograms() }

        assertEquals(count, functions.size)
        assertEquals(16, functions.count { it.name == "end" }, "functions with a name")
        assertEquals("end", functions[count - 16].name)
    }

    @Test
    fun `origins that refer to each other end the search`() {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to dwarfBytes {
                abbreviation(1, COMPILE_UNIT, true)
                abbreviation(2, SUBPROGRAM, false, ABSTRACT_ORIGIN to REF4, LOW_PC to ADDR, HIGH_PC to DATA4)
                u1(0)
            },
            ".debug_info" to dwarfBytes {
                unit(version = 5) {
                    u1(1)
                    val first = size + 4
                    val second = first + 1 + 4 + 4 + 4
                    u1(2).u4(second.toLong()).u4(0x10).u4(8)
                    u1(2).u4(first.toLong()).u4(0x20).u4(8)
                    u1(0)
                }
            },
        )

        val functions = with(DwarfVariableInfoExtractor(dwarf)) { dwarf.buffer.extractSubprograms() }

        assertEquals(listOf<Pair<String?, Int?>>(null to 0x10, null to 0x20), functions.map { it.name to it.lowPc })
    }
}
