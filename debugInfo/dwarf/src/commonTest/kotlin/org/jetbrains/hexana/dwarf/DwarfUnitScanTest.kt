package org.jetbrains.hexana.dwarf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private const val COMPILE_UNIT = 0x11
private const val VARIABLE = 0x34
private const val NAME = 0x03
private const val DECL_LINE = 0x3b
private const val DATA1 = 0x0b
private const val STRING = 0x08
private const val UNKNOWN_FORM = 0x7e

private class Cancelled : RuntimeException()

class DwarfUnitScanTest {

    /** 1: unit with children, 2: variable with a line, 3: unit that uses a form nobody knows. */
    private val abbreviations = dwarfBytes {
        abbreviation(1, COMPILE_UNIT, hasChildren = true)
        abbreviation(2, VARIABLE, hasChildren = false, DECL_LINE to DATA1)
        abbreviation(3, COMPILE_UNIT, hasChildren = true, NAME to UNKNOWN_FORM, DECL_LINE to DATA1)
        u1(0)
    }

    private fun DwarfBytes.variable(line: Int) = u1(2).u1(line)

    private fun DwarfBytes.unitWithVariable(line: Int) = unit(version = 5) {
        u1(1)
        variable(line)
        u1(0)
    }

    private fun HandMadeDwarf.scan(checkCancelled: () -> Unit = {}) =
        with(debugInfoSection()!!) { buffer.scanUnits(checkCancelled) }

    private fun HandMadeDwarf.scanLines(checkCancelled: () -> Unit = {}) =
        with(debugLineSection()!!) { buffer.scanLineUnits(checkCancelled) }

    private fun DwarfInfoScan.variableLines(): List<List<Int?>> = units.map { it.variableLines() }

    private fun CompilationUnitHeader<*>.variableLines(): List<Int?> =
        children.single().children.map { it.field(Attribute.DW_AT_decl_line).intValue }

    @Test
    fun `unknown form loses only its own unit`() {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to abbreviations,
            ".debug_info" to dwarfBytes {
                unit(version = 5) { u1(3).u1(0x55).u1(9).u1(0) }
                unitWithVariable(line = 7)
            },
        )

        val scan = dwarf.scan()

        assertEquals(listOf(listOf<Int?>(7)), scan.variableLines())
        val failure = scan.failures.single()
        assertEquals(dwarf.offsetOf(".debug_info"), failure.offset)
        assertEquals(unitHeaderSize(version = 5, dwarf64 = false), failure.headerSize)
        assertEquals(UNKNOWN_FORM, assertIs<UnsupportedDwarfFormException>(failure.cause).code.toInt())
        assertEquals(false, failure.scanStopped)
    }

    /** The value ends in the next unit, which is there completely. */
    @Test
    fun `value that goes on after the end of its unit loses only this unit`() {
        val values = mapOf<Pair<String, Int>, DwarfBytes.() -> Unit>(
            ("data4" to 0x06) to { u2(1) },
            ("string" to STRING) to { u1(0x41) },
            ("block1" to 0x0a) to { u1(8) },
            ("block4" to 0x04) to { u4(8) },
            ("exprloc" to 0x18) to { uleb(8) },
        )
        for ((form, value) in values) {
            val dwarf = handMadeDwarf(
                ".debug_abbrev" to dwarfBytes {
                    abbreviation(1, COMPILE_UNIT, hasChildren = true)
                    abbreviation(2, VARIABLE, hasChildren = false, DECL_LINE to DATA1)
                    abbreviation(3, COMPILE_UNIT, hasChildren = false, NAME to form.second)
                    u1(0)
                },
                ".debug_info" to dwarfBytes {
                    unit(version = 5) {
                        u1(3)
                        value()
                    }
                    unitWithVariable(line = 7)
                },
            )

            val scan = dwarf.scan()

            assertEquals(listOf(dwarf.offsetOf(".debug_info")), scan.failures.map { it.offset }, "failed units, ${form.first}")
            assertEquals(false, scan.failures.single().scanStopped)
            assertEquals(listOf(listOf<Int?>(7)), scan.variableLines(), form.first)
        }
    }

    @Test
    fun `line table header that goes on after the end of its table loses only this table`() {
        val versions = mapOf(
            4 to dwarfBytes {
                u4(20).u2(4).u4(14)
                u1(1).u1(1).u1(1).u1(0xfb).u1(14).u1(1)
                string("folder") // the list of directories has no end
                u1(0x41)
            },
            5 to dwarfBytes {
                lineTable { u1(1).uleb(1).uleb(STRING.toLong()).uleb(1).u1(0x41) } // the name of the directory has no end
            },
        )
        for ((version, table) in versions) {
            val dwarf = handMadeDwarf(".debug_line" to dwarfBytes {
                raw(table)
                lineTable()
            })

            val scan = dwarf.scanLines()

            assertEquals(listOf(dwarf.offsetOf(".debug_line")), scan.failures.map { it.offset }, "failed tables, version $version")
            assertEquals(1, scan.units.size)
        }
    }

    /** Every directory and file takes at least one byte. A larger number must not reserve memory. */
    @Test
    fun `line table with more directories or files than bytes is reported`() {
        val formats = mapOf<String, DwarfBytes.() -> Unit>(
            "no format" to { u1(0) },
            "a format without bytes" to { u1(1).uleb(1).uleb(0x19) }, // DW_FORM_flag_present
        )
        for (count in listOf(1_000_000L, 1L shl 32)) for ((name, format) in formats) for (ofFiles in listOf(false, true)) {
            val dwarf = handMadeDwarf(".debug_line" to dwarfBytes {
                lineTable {
                    if (ofFiles) u1(0).u1(0)
                    format()
                    uleb(count)
                    if (!ofFiles) u1(0).u1(0)
                }
                lineTable()
            })

            val scan = dwarf.scanLines()

            val case = "$count ${if (ofFiles) "files" else "directories"}, $name"
            assertEquals(listOf(dwarf.offsetOf(".debug_line")), scan.failures.map { it.offset }, "failed tables, $case")
            assertIs<IllegalArgumentException>(scan.failures.single().cause, case)
            assertEquals(1, scan.units.size, case)
        }
    }

    @Test
    fun `scanDwarfInfo returns the units that were read`() {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to abbreviations,
            ".debug_info" to dwarfBytes {
                unitWithVariable(line = 5)
                unit(version = 5) { u1(3).u1(0x55).u1(9).u1(0) }
                unitWithVariable(line = 7)
            },
        )

        assertEquals(listOf(listOf<Int?>(5), listOf<Int?>(7)), dwarf.units().map { it.variableLines() })
    }

    @Test
    fun `unit length past the section end stops the scan`() {
        var secondUnit = 0
        val info = dwarfBytes {
            unitWithVariable(line = 7)
            secondUnit = size
            u4(0x7fffffff)
            u2(5)
            repeat(20) { u1(1) }
        }
        val dwarf = handMadeDwarf(".debug_abbrev" to abbreviations, ".debug_info" to info)

        val scan = dwarf.scan()

        assertEquals(listOf(listOf<Int?>(7)), scan.variableLines())
        val failure = scan.failures.single()
        assertEquals(true, failure.scanStopped)
        assertEquals(dwarf.offsetOf(".debug_info") + secondUnit, failure.offset)
    }

    @Test
    fun `line table length past the section end stops the scan`() {
        var secondTable = 0
        val dwarf = handMadeDwarf(".debug_line" to dwarfBytes {
            lineTable()
            secondTable = size
            u4(0x7fffffff)
            repeat(20) { u1(1) }
        })

        val scan = dwarf.scanLines()

        assertEquals(1, scan.units.size)
        assertEquals(true, scan.failures.single().scanStopped)
        assertEquals(dwarf.offsetOf(".debug_line") + secondTable, scan.failures.single().offset)
    }

    @Test
    fun `line table of an unknown version is reported and the next one is read`() {
        val dwarf = handMadeDwarf(".debug_line" to dwarfBytes {
            lineTable(version = 9)
            lineTable()
        })

        val scan = dwarf.scanLines()

        assertEquals(1, scan.units.size)
        assertEquals(dwarf.offsetOf(".debug_line"), scan.failures.single().offset)
        assertEquals(false, scan.failures.single().scanStopped)
    }

    @Test
    fun `line table of DWARF 5 in the 64-bit form is reported`() {
        val dwarf = handMadeDwarf(".debug_line" to dwarfBytes {
            u4(0xffffffffL).fixed(24, 8)
            u2(5).u1(4).u1(0).fixed(12, 8)
            repeat(12) { u1(1) }
            lineTable()
        })

        val scan = dwarf.scanLines()

        assertEquals(1, scan.units.size)
        assertIs<Exception>(scan.failures.single().cause)
    }

    @Test
    fun `zero padding between units is stepped over`() {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to abbreviations,
            ".debug_info" to dwarfBytes {
                unitWithVariable(line = 5)
                u4(0)
                unitWithVariable(line = 7)
            },
        )

        val scan = dwarf.scan()

        assertEquals(listOf(listOf<Int?>(5), listOf<Int?>(7)), scan.variableLines())
        assertEquals(0, scan.failures.size)
    }

    @Test
    fun `zero padding between line tables is stepped over`() {
        val dwarf = handMadeDwarf(".debug_line" to dwarfBytes {
            lineTable()
            u4(0)
            lineTable()
        })

        val scan = dwarf.scanLines()

        assertEquals(2, scan.units.size)
        assertEquals(0, scan.failures.size)
    }

    /** No closing null entry: the last variable ends exactly where the unit ends. */
    @Test
    fun `entry in the last bytes of a unit is read`() {
        val read = listOf(4 to false, 4 to true, 5 to false, 5 to true).associateWith { (version, dwarf64) ->
            val dwarf = handMadeDwarf(
                ".debug_abbrev" to abbreviations,
                ".debug_info" to dwarfBytes {
                    unit(version, dwarf64) {
                        u1(1)
                        for (line in 1..8) variable(line)
                    }
                },
            )
            dwarf.units().single().variableLines()
        }

        assertEquals(read.mapValues { (1..8).toList<Int?>() }, read)
    }

    @Test
    fun `cancel leaves the scan of units`() = assertCancelLeaves { check ->
        handMadeDwarf(
            ".debug_abbrev" to abbreviations,
            ".debug_info" to dwarfBytes {
                unitWithVariable(line = 5)
                unitWithVariable(line = 7)
            },
        ).scan(check)
    }

    @Test
    fun `cancel leaves the scan of one large unit`() = assertCancelLeaves { check ->
        handMadeDwarf(
            ".debug_abbrev" to abbreviations,
            ".debug_info" to dwarfBytes {
                unit(version = 5) {
                    u1(1)
                    repeat(1500) { variable(1) }
                    u1(0)
                }
            },
        ).scan(check)
    }

    @Test
    fun `cancel leaves the scan of line tables`() = assertCancelLeaves { check ->
        handMadeDwarf(".debug_line" to dwarfBytes {
            lineTable()
            lineTable()
        }).scanLines(check)
    }

    private fun assertCancelLeaves(scan: (checkCancelled: () -> Unit) -> Unit) {
        var calls = 0
        assertFailsWith<Cancelled> { scan { if (++calls == 2) throw Cancelled() } }
        assertEquals(2, calls)
    }

    @Test
    fun `unknown tag keeps its code and the other entries are read`() {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to dwarfBytes {
                abbreviation(1, COMPILE_UNIT, hasChildren = true)
                abbreviation(2, VARIABLE, hasChildren = false, DECL_LINE to DATA1)
                abbreviation(4, 0x4123, hasChildren = false, NAME to STRING)
                u1(0)
            },
            ".debug_info" to dwarfBytes {
                unit(version = 5) {
                    u1(1)
                    u1(4).string("odd")
                    variable(7)
                    u1(0)
                }
            },
        )

        val entries = with(dwarf.debugAbbrevSection()!!) { dwarf.buffer.scanDwarfAbbrev() }.values.single()
        assertEquals(listOf(COMPILE_UNIT, VARIABLE, 0x4123), entries.map { it.tagCode.toInt() })

        val (odd, variable) = dwarf.units().single().children.single().children
        assertEquals("DW_TAG_unknown", odd.tag.name)
        assertEquals("odd", odd.field(Attribute.DW_AT_name).value)
        assertEquals(7, variable.field(Attribute.DW_AT_decl_line).intValue)
    }

    @Test
    fun `tags of DWARF 5 and the GNU template tags have names`() {
        val names = mapOf(
            0x44 to "coarray_type", 0x45 to "generic_subrange", 0x46 to "dynamic_type", 0x47 to "atomic_type",
            0x48 to "call_site", 0x49 to "call_site_parameter", 0x4a to "skeleton_unit", 0x4b to "immutable_type",
            0x4106 to "GNU_template_template_param", 0x4107 to "GNU_template_parameter_pack",
            0x4108 to "GNU_formal_parameter_pack",
        ).mapValues { "DW_TAG_${it.value}" }

        assertEquals(names, names.mapValues { (code, _) -> findTag(code.toUShort()).name })
    }

    @Test
    fun `the entry for unknown tags stands for no real code`() {
        val taken = Tag.entries.filter { it.name != "DW_TAG_unknown" }.map { it.value }

        assertEquals(taken.map { it to true }, taken.map { it to (findTag(it).name != "DW_TAG_unknown") })
        assertEquals("DW_TAG_unknown", findTag(0x7fu).name)
    }

    @Test
    fun `unknown attribute keeps its code and the other values are read`() {
        val dwarf = handMadeDwarf(
            ".debug_abbrev" to dwarfBytes {
                abbreviation(1, COMPILE_UNIT, hasChildren = false, 0x1abc to DATA1, DECL_LINE to DATA1)
                u1(0)
            },
            ".debug_info" to dwarfBytes { unit(version = 5) { u1(1).u1(3).u1(7) } },
        )

        val (unknown, line) = dwarf.units().single().children.single().attributes

        assertEquals(0x1abc, assertIs<DW_AT_user_defined>(unknown.attribute.name).value.toInt())
        assertEquals(3, unknown.intValue)
        assertEquals(7, line.intValue)
    }
}
