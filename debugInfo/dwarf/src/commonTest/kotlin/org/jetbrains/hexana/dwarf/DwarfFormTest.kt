package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DwarfFormTest {

    private class TestUnit(override val offsetSize: UByte, override val addressSize: UByte) : DwarfUnit {
        override val version: Int = 5
    }

    /** Encoded bytes of a form and the value they stand for; [value] is a list for a byte array. */
    private class FormCase(val value: Any, val bytes: ByteArray)

    private fun form(value: Any, write: DwarfBytes.() -> Unit) = FormCase(value, dwarfBytes(write))

    /** Every standard form by its code. All values have the highest bit set, so a missing or wrong sign shows. */
    private fun standardForms(offsetSize: Int, addressSize: Int): Map<Int, FormCase> {
        val long = 0xf1e2d3c4b5a69788uL
        fun offset(): FormCase =
            if (offsetSize == 4) form(0xf1e2d3c4u) { u4(0xf1e2d3c4L) } else form(long) { fixed(long.toLong(), 8) }
        val block = listOf<Byte>(-1, 2, -3)
        fun DwarfBytes.content() = raw(block.toByteArray())
        val one = form(0xf1.toUByte()) { u1(0xf1) }
        val two = form(0xf1e2.toUShort()) { u2(0xf1e2) }
        val three = form(0xf1e2d3u) { fixed(0xf1e2d3, 3) }
        val four = form(0xf1e2d3c4u) { u4(0xf1e2d3c4L) }
        val eight = form(long) { fixed(long.toLong(), 8) }
        val uleb = form(300L) { uleb(300) }
        return mapOf(
            0x01 to if (addressSize == 4) four else eight, // addr
            0x03 to form(block) { u2(3).content() }, // block2
            0x04 to form(block) { u4(3).content() }, // block4
            0x05 to two, 0x06 to four, 0x07 to eight, // data2, data4, data8
            0x08 to form("text") { string("text") },
            0x09 to form(block) { uleb(3).content() }, // block
            0x0a to form(block) { u1(3).content() }, // block1
            0x0b to one, 0x0c to one, // data1, flag
            0x0d to form(-2L) { u1(0x7e) }, // sdata
            0x0e to offset(), // strp
            0x0f to uleb, // udata
            0x10 to offset(), // ref_addr
            0x11 to one, 0x12 to two, 0x13 to four, 0x14 to eight, 0x15 to uleb, // ref1, ref2, ref4, ref8, ref_udata
            0x16 to form(0xf1e2.toUShort()) { uleb(0x05).u2(0xf1e2) }, // indirect, here to data2
            0x17 to offset(), // sec_offset
            0x18 to form(block) { uleb(3).content() }, // exprloc
            0x19 to form(true) {}, // flag_present
            0x1a to uleb, 0x1b to uleb, // strx, addrx
            0x1c to four, // ref_sup4
            0x1d to offset(), // strp_sup
            0x1e to form(List(16) { (it - 8).toByte() }) { repeat(16) { u1(it - 8) } }, // data16
            0x1f to form(0x11223344) { fixed(0x11223344, offsetSize) }, // line_strp
            0x20 to eight, // ref_sig8
            0x21 to form(-3L) {}, // implicit_const
            0x22 to uleb, 0x23 to uleb, // loclistx, rnglistx
            0x24 to eight, // ref_sup8
            0x25 to one, 0x26 to two, 0x27 to three, 0x28 to four, // strx1 to strx4
            0x29 to one, 0x2a to two, 0x2b to three, 0x2c to four, // addrx1 to addrx4
        )
    }

    @Test
    fun `width and value of every form`() {
        assertEveryForm { unit, form -> if (form.value.toInt() == 0x21) -3L else readForm(form, unit) }
    }

    @Test
    fun `width and value of every form together with its form`() {
        assertEveryForm { unit, form -> readFormValue(form, unit, implicitConst = -3L).value }
    }

    private fun assertEveryForm(read: CommonByteBuffer.(DwarfUnit, Form) -> Any) {
        for (offsetSize in listOf(4, 8)) {
            for (addressSize in listOf(4, 8)) {
                val unit = TestUnit(offsetSize.toUByte(), addressSize.toUByte())
                val cases = standardForms(offsetSize, addressSize)
                assertEquals((listOf(0x01) + (0x03..0x2c)), cases.keys.toList())

                val expected = cases.map { (code, case) -> "${code.toString(16)}: ${describe(case.value)}, ${case.bytes.size} bytes" }
                val actual = cases.map { (code, case) ->
                    val buffer = (case.bytes + ByteArray(8) { 0x55 }).toCommonByteBuffer()
                    val value = runCatching { describe(buffer.read(unit, findForm(code.toUShort())!!)) }.getOrElse { it.toString() }
                    "${code.toString(16)}: $value, ${buffer.position()} bytes"
                }
                assertEquals(expected.joinToString("\n"), actual.joinToString("\n"), "offsets of $offsetSize, addresses of $addressSize")
            }
        }
    }

    /** Value and type; the types of numbers are named here because Kotlin/JS does not tell `Int` from `Short`. */
    private fun describe(value: Any): String = when (value) {
        is ByteArray -> value.toList().toString()
        is Long -> "Long $value"
        is ULong -> "ULong $value"
        is UInt -> "UInt $value"
        is UShort -> "UShort $value"
        is UByte -> "UByte $value"
        else -> value.toString()
    }

    private val unit32 = TestUnit(4.toUByte(), 4.toUByte())

    @Test
    fun `names of the forms that were wrong`() {
        val names = mapOf(0x24 to "ref_sup8", 0x27 to "strx3", 0x28 to "strx4", 0x2b to "addrx3", 0x2c to "addrx4")
            .mapValues { "DW_FORM_${it.value}" }

        assertEquals(names, names.mapValues { (code, _) -> findForm(code.toUShort()).toString() })
    }

    @Test
    fun `sdata is signed`() {
        val buffer = dwarfBytes { u1(0x7b).u1(0xff).u1(0x7e) }.toCommonByteBuffer()

        assertEquals(-5L, buffer.readForm(Form.DW_FORM_sdata, unit32))
        assertEquals(-129L, buffer.readForm(Form.DW_FORM_sdata, unit32))
        assertEquals(3, buffer.position())
    }

    @Test
    fun `implicit constant takes no bytes`() {
        val buffer = byteArrayOf(0x55).toCommonByteBuffer()

        val read = buffer.readFormValue(Form.DW_FORM_implicit_const, unit32, implicitConst = -5)

        assertEquals(-5L, read.value)
        assertEquals(Form.DW_FORM_implicit_const, read.form)
        assertEquals(0, buffer.position())
    }

    @Test
    fun `indirect reports the form in front of the value`() {
        val buffer = dwarfBytes { uleb(0x0b).u1(0xf1).u1(0x55) }.toCommonByteBuffer()

        val read = buffer.readFormValue(Form.DW_FORM_indirect, unit32, implicitConst = null)

        assertEquals(0xf1.toUByte(), read.value)
        assertEquals(Form.DW_FORM_data1, read.form)
        assertEquals(2, buffer.position())
    }

    @Test
    fun `field of an entry has the real form`() {
        val attribute = DwarfAttribute(0, 0, Attribute.DW_AT_name, Form.DW_FORM_indirect)
        val section = DwarfInfoSection(0, 0, handMadeDwarf())
        val buffer = dwarfBytes { uleb(0x08).string("text") }.toCommonByteBuffer()

        val field = with(section) { buffer.readAttribute(unit32, attribute) }

        assertEquals("text", field.value)
        assertEquals(Form.DW_FORM_string, field.form)
        assertEquals(6, field.valueSize)
    }

    @Test
    fun `forms that cannot be read`() {
        for (code in listOf(0x7e, 0x1f01)) assertUnsupported(code, Form.DW_FORM_Unknown(code.toUShort()), ByteArray(8))
        // indirect to nothing, to implicit_const, to another indirect, to a form nobody knows
        for (code in listOf(0x00, 0x21, 0x16, 0x7e)) {
            assertUnsupported(code, Form.DW_FORM_indirect, byteArrayOf(code.toByte(), 0x0b, 0x01))
        }
    }

    private fun assertUnsupported(code: Int, form: Form, bytes: ByteArray) {
        val failure = assertFailsWith<UnsupportedDwarfFormException>("form $code") {
            bytes.toCommonByteBuffer().readForm(form, unit32)
        }
        assertEquals(code, failure.code.toInt())
    }

    @Test
    fun `block that is longer than the data is not allocated`() {
        val lengths = mapOf<Form, ByteArray>(
            Form.DW_FORM_block4 to dwarfBytes { u4(0x7ffffff0) },
            Form.DW_FORM_block to dwarfBytes { uleb(0x7ffffff0) },
            Form.DW_FORM_exprloc to dwarfBytes { uleb(0x7ffffff0) },
        )
        for ((form, bytes) in lengths) {
            val buffer = (bytes + ByteArray(4)).toCommonByteBuffer()

            // On the JVM an allocation of this size is an OutOfMemoryError, which is not an Exception.
            assertFailsWith<Exception>("$form") { buffer.readForm(form, unit32) }
        }
    }

    @Test
    fun `line string offsets use DWARF offset size instead of address size`() {
        val buffer = byteArrayOf(
            0x78,
            0x56,
            0x34,
            0x12,
            0x7f,
        ).toCommonByteBuffer()
        val unit = object : DwarfUnit {
            override val version: Int = 5
            override val addressSize: UByte = 8.toUByte()
            override val offsetSize: UByte = 4.toUByte()
        }

        val formValue = buffer.readForm(Form.DW_FORM_line_strp, unit)

        assertEquals(0x12345678, formValue)
        assertEquals(4, buffer.position())
    }

    @Test
    fun `section offsets use DWARF offset size while addresses use address size`() {
        val sectionOffsetBytes = byteArrayOf(
            0x44,
            0x33,
            0x22,
            0x11,
            0x7f,
        ).toCommonByteBuffer()
        val addressBytes = byteArrayOf(
            0x08,
            0x07,
            0x06,
            0x05,
            0x04,
            0x03,
            0x02,
            0x01,
        ).toCommonByteBuffer()
        val unit = object : DwarfUnit {
            override val version: Int = 5
            override val addressSize: UByte = 8.toUByte()
            override val offsetSize: UByte = 4.toUByte()
        }

        assertEquals(0x11223344u, sectionOffsetBytes.readForm(Form.DW_FORM_sec_offset, unit))
        assertEquals(4, sectionOffsetBytes.position())
        assertEquals(0x0102030405060708uL, addressBytes.readForm(Form.DW_FORM_addr, unit))
        assertEquals(8, addressBytes.position())
    }

    @Test
    fun `reference addresses use offset size for DWARF v3 and newer`() {
        val buffer = byteArrayOf(
            0x44,
            0x33,
            0x22,
            0x11,
            0x7f,
        ).toCommonByteBuffer()
        val unit = object : DwarfUnit {
            override val version: Int = 4
            override val addressSize: UByte = 8.toUByte()
            override val offsetSize: UByte = 4.toUByte()
        }

        assertEquals(0x11223344u, buffer.readForm(Form.DW_FORM_ref_addr, unit))
        assertEquals(4, buffer.position())
    }

    @Test
    fun `reference addresses use address size for DWARF v2`() {
        val buffer = byteArrayOf(
            0x08,
            0x07,
            0x06,
            0x05,
            0x04,
            0x03,
            0x02,
            0x01,
        ).toCommonByteBuffer()
        val unit = object : DwarfUnit {
            override val version: Int = 2
            override val addressSize: UByte = 8.toUByte()
            override val offsetSize: UByte = 4.toUByte()
        }

        assertEquals(0x0102030405060708uL, buffer.readForm(Form.DW_FORM_ref_addr, unit))
        assertEquals(8, buffer.position())
    }

    @Test
    fun `line string offset rejects Int overflow`() {
        val buffer = byteArrayOf(
            0x00,
            0x00,
            0x00,
            0x80.toByte(),
            0x00,
            0x00,
            0x00,
            0x00,
        ).toCommonByteBuffer()
        val unit = object : DwarfUnit {
            override val version: Int = 5
            override val addressSize: UByte = 8.toUByte()
            override val offsetSize: UByte = 8.toUByte()
        }

        assertFailsWith<IllegalArgumentException> {
            buffer.readForm(Form.DW_FORM_line_strp, unit)
        }
    }
}
