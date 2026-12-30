package org.jetbrains.hexana.dwarf

import org.jetbrains.hexana.io.CommonByteBuffer

interface DwarfUnit {
    val version: Int
    val addressSize: UByte
    // DWARF section offsets are sized by the DWARF32/DWARF64 format, not by the
    // target address size. See DWARF v5 section 7.4 and 7.5.5.
    // https://dwarfstd.org/doc/DWARF5.pdf
    val offsetSize: UByte get() = addressSize

    /** Position in the buffer behind the last byte of the unit. */
    val end: Int get() = Int.MAX_VALUE
}

/** A value with the form it was stored in; for `DW_FORM_indirect` that is the form named in `.debug_info`. */
class DwarfFormValue(val form: Form, val value: Any)

/** A form that Hexana cannot read. Only the unit that uses it is lost. */
class UnsupportedDwarfFormException(val code: UShort) :
    IllegalArgumentException("Unsupported DWARF form 0x${code.toString(16)}")

/** Like [readForm], with the real form after `DW_FORM_indirect`. [implicitConst] is the value stored in the abbreviation. */
fun CommonByteBuffer.readFormValue(form: Form, header: DwarfUnit, implicitConst: Long?): DwarfFormValue = when (form) {
    Form.DW_FORM_indirect -> {
        val code = getULEB128().toUShort()
        val realForm = findForm(code)
        if (realForm == null || realForm == Form.DW_FORM_indirect || realForm == Form.DW_FORM_implicit_const) {
            throw UnsupportedDwarfFormException(code)
        }
        readFormValue(realForm, header, implicitConst = null)
    }

    Form.DW_FORM_implicit_const -> DwarfFormValue(form, implicitConst ?: throw UnsupportedDwarfFormException(form.value))
    else -> DwarfFormValue(form, readDirectForm(form, header))
}

fun CommonByteBuffer.readForm(
    form: Form,
    header: DwarfUnit
): Any = readFormValue(form, header, implicitConst = null).value

private fun CommonByteBuffer.readDirectForm(form: Form, header: DwarfUnit): Any = when (form) {
    Form.DW_FORM_flag, Form.DW_FORM_ref1, Form.DW_FORM_data1, Form.DW_FORM_strx1, Form.DW_FORM_addrx1 -> get().toUByte()
    Form.DW_FORM_ref2, Form.DW_FORM_data2, Form.DW_FORM_strx2, Form.DW_FORM_addrx2 -> getShortLE().toUShort()
    Form.DW_FORM_strx3, Form.DW_FORM_addrx3 -> {
        val low = getShortLE().toUShort().toUInt()
        low or (get().toUByte().toUInt() shl 16)
    }

    Form.DW_FORM_ref4, Form.DW_FORM_data4, Form.DW_FORM_strx4, Form.DW_FORM_addrx4, Form.DW_FORM_ref_sup4 -> getIntLE().toUInt()
    Form.DW_FORM_ref8, Form.DW_FORM_data8, Form.DW_FORM_ref_sup8, Form.DW_FORM_ref_sig8 -> getLongLE().toULong()
    Form.DW_FORM_data16 -> readBytes(16, header.end)
    Form.DW_FORM_strp, Form.DW_FORM_sec_offset, Form.DW_FORM_strp_sup -> when (header.offsetSize) {
        4.toUByte() -> getIntLE().toUInt()
        8.toUByte() -> getLongLE().toULong()
        else -> throw IllegalArgumentException("Unsupported DWARF offset size: ${header.offsetSize}")
    }

    Form.DW_FORM_ref_addr -> when (val size = if (header.version <= 2) header.addressSize else header.offsetSize) {
        4.toUByte() -> getIntLE().toUInt()
        8.toUByte() -> getLongLE().toULong()
        else -> throw IllegalArgumentException("Unsupported DWARF reference address size: $size")
    }

    Form.DW_FORM_addr -> when (header.addressSize) {
        4.toUByte() ->  getIntLE().toUInt()
        8.toUByte() ->  getLongLE().toULong()
        else -> throw IllegalArgumentException("Unsupported address size: ${header.addressSize}")
    }

    Form.DW_FORM_flag_present -> true
    Form.DW_FORM_string -> readStringZ()

    Form.DW_FORM_sdata -> getSLEB128()

    Form.DW_FORM_udata,
    Form.DW_FORM_ref_udata,
    Form.DW_FORM_strx,
    Form.DW_FORM_addrx,
    Form.DW_FORM_loclistx,
    Form.DW_FORM_rnglistx -> getULEB128()

    Form.DW_FORM_block1 -> readBytes(get().toUByte().toLong(), header.end)
    Form.DW_FORM_block2 -> readBytes(getShortLE().toUShort().toLong(), header.end)
    Form.DW_FORM_block4 -> readBytes(getIntLE().toUInt().toLong(), header.end)
    Form.DW_FORM_block, Form.DW_FORM_exprloc -> readBytes(getULEB128(), header.end)

    // read from v4 .debug_str
    // read from v5 .debug_line_str
    Form.DW_FORM_line_strp -> {
        when (header.offsetSize) {
             4.toUByte() -> getIntLE().toUInt().toInt()
             8.toUByte() -> getLongLE().toULong().toIntExact("DW_FORM_line_strp")
            else -> throw IllegalArgumentException("Unsupported DWARF offset size: ${header.offsetSize}")
        }
    }
    else -> throw UnsupportedDwarfFormException(form.value)
}

/** Reads [length] bytes in front of [end]. The length comes from the file, so it is checked before the array is allocated. */
internal fun CommonByteBuffer.readBytes(length: Long, end: Int = limit()): ByteArray {
    val left = minOf(end, limit()) - position()
    require(length in 0..left.toLong()) { "Block of $length bytes, but only $left are left" }
    return ByteArray(length.toInt()).also { get(it, 0, it.size) }
}

private fun ULong.toIntExact(formName: String): Int {
    require(this <= Int.MAX_VALUE.toULong()) {
        "$formName offset $this does not fit into Int"
    }
    return toInt()
}

/**
 * Walks the units of one section by their length fields.
 *
 * A unit that cannot be read, or whose content does not fit into its length, becomes a [DwarfUnitFailure], and the walk goes on
 * behind it. What [checkCancelled] throws leaves the walk.
 */
internal class DwarfUnitWalk(private val section: DwarfSection, private val checkCancelled: () -> Unit) {
    val failures = mutableListOf<DwarfUnitFailure>()
    private var cancelled = false

    fun checkCancelled() {
        cancelled = true
        checkCancelled.invoke()
        cancelled = false
    }

    /** Calls [readUnit] at the header of each unit. It calls `headerRead` as soon as it has read the header. */
    fun <T> CommonByteBuffer.readUnits(readUnit: (headerRead: () -> Unit) -> T): List<T> {
        val units = mutableListOf<T>()
        val end = minOf(section.contentOffset + section.contentSize, limit())
        var offset = section.contentOffset
        while (offset < end) {
            checkCancelled()
            position(offset)
            var headerSize = minOf(4, end - offset)
            val unitEnd = try {
                require(end - offset >= 4) { "Unit length is cut off" }
                var length = getIntLE().toUInt().toULong()
                if (length == 0UL) {
                    offset += 4
                    continue
                }
                if (length == 0xFFFFFFFFUL) {
                    require(end - offset >= 12) { "Unit length is cut off" }
                    length = getLongLE().toULong()
                    headerSize = 12
                }
                require(length <= (end - offset - headerSize).toULong()) { "Unit length $length exceeds the section" }
                offset + headerSize + length.toInt()
            } catch (e: IllegalArgumentException) {
                failures.add(DwarfUnitFailure(offset, headerSize, e, scanStopped = true))
                return units
            }
            position(offset)
            try {
                val unit = readUnit { headerSize = position() - offset }
                require(position() <= unitEnd) { "The content goes ${position() - unitEnd} bytes past the end of the unit" }
                units.add(unit)
            } catch (e: Throwable) { // Kotlin/JS reports a read past the end by a native error
                if (cancelled) throw e
                failures.add(DwarfUnitFailure(offset, headerSize, e))
            }
            offset = unitEnd
        }
        return units
    }
}
