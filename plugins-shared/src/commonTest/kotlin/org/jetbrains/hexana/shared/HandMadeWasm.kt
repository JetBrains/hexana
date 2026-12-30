package org.jetbrains.hexana.shared

/**
 * A Wasm module with DWARF 4 written by hand. Addresses count from the content of the code section.
 *
 * It is DWARF 4 so that the tests are about addresses only, not about new forms.
 */
internal class HandMadeWasm(
    /** Sizes of the function bodies, below 128. Null: the module has no code section. */
    private val bodySizes: List<Int>?,
    private val functions: List<Function> = emptyList(),
    /** Every line table names the one file `hand.c`. Only the first one belongs to the unit. */
    private val lineTables: List<List<Sequence>>,
    /** Written as it is instead of [lineTables]. */
    private val rawLineSection: ByteArray? = null,
) {
    class Function(val name: String, val start: Long, val size: Int, val variables: List<Variable>)

    /** [local]: index of the Wasm local that holds the value. Null: the location is in a list that is not in the module. */
    class Variable(val name: String, val local: Int?)

    /** Rows up to an end mark. The table sets [address] first and then moves to each of [rows], pairs of address and line. */
    class Sequence(val address: Long, vararg val rows: Pair<Long, Int>)

    /** Where the content of the code section starts in [bytes]. */
    var codeStart: ULong = 0uL
        private set

    val bytes: ByteArray = write()

    private fun write(): ByteArray {
        val module = Bytes().raw(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
        if (bodySizes != null) {
            module.section(1) { raw(byteArrayOf(1, 0x60, 0, 0)) }
            module.section(3) {
                uleb(bodySizes.size.toLong())
                repeat(bodySizes.size) { u1(0) }
            }
            val code = Bytes().apply {
                u1(bodySizes.size)
                for (size in bodySizes) {
                    u1(size)
                    u1(0) // no locals
                    repeat(size - 2) { u1(1) } // nop
                    u1(0x0b) // end
                }
            }
            module.section(10) { raw(code.toByteArray()) }
            codeStart = (module.size - code.size).toULong()
        }
        module.customSection(".debug_abbrev", Bytes().apply { abbreviations() })
        module.customSection(".debug_info", Bytes().apply { unit() })
        val lines = rawLineSection?.let { Bytes().raw(it) } ?: Bytes().apply { lineTables.forEach { lineTable(it) } }
        module.customSection(".debug_line", lines)
        return module.toByteArray()
    }

    private fun Bytes.abbreviations() {
        fun entry(code: Int, tag: Int, hasChildren: Int, vararg attributes: Pair<Int, Int>) {
            u1(code).u1(tag).u1(hasChildren)
            attributes.forEach { (name, form) -> u1(name).u1(form) }
            u1(0).u1(0)
        }
        // Forms: 0x01 addr, 0x06 data4, 0x08 string, 0x0b data1, 0x13 ref4, 0x17 sec_offset, 0x18 exprloc.
        entry(1, 0x11, 1, 0x03 to 0x08, 0x11 to 0x01, 0x12 to 0x06, 0x10 to 0x17) // unit: name, low_pc, high_pc, stmt_list
        entry(2, 0x2e, 1, 0x03 to 0x08, 0x11 to 0x01, 0x12 to 0x06) // function: name, low_pc, high_pc
        entry(3, 0x34, 0, 0x03 to 0x08, 0x49 to 0x13, 0x02 to 0x18) // variable in a Wasm local: name, type, location
        entry(4, 0x34, 0, 0x03 to 0x08, 0x49 to 0x13, 0x02 to 0x17) // variable with a location list
        entry(5, 0x24, 0, 0x03 to 0x08, 0x3e to 0x0b, 0x0b to 0x0b) // base type: name, encoding, size
        u1(0)
    }

    private fun Bytes.unit() {
        val headerSize = 11
        val content = Bytes().apply {
            u1(1).string("hand.c").u4(if (bodySizes == null) 0 else 2).u4(0x400).u4(0)
            val type = headerSize + size
            u1(5).string("int").u1(5).u1(4)
            for (function in functions) {
                u1(2).string(function.name).u4(function.start).u4(function.size.toLong())
                for (variable in function.variables) {
                    u1(if (variable.local != null) 3 else 4).string(variable.name).u4(type.toLong())
                    if (variable.local != null) u1(3).u1(0xed).u1(0).u1(variable.local) else u4(0)
                }
                u1(0)
            }
            u1(0)
        }
        u4((headerSize - 4 + content.size).toLong())
        u1(4).u1(0).u4(0).u1(4) // version 4, abbreviations at 0, address size 4
        raw(content.toByteArray())
    }

    private fun Bytes.lineTable(sequences: List<Sequence>) {
        val header = Bytes().apply {
            u1(1).u1(1).u1(1).u1(0xfb).u1(14).u1(13) // instruction length, operations, is_stmt, line_base -5, line_range, opcode_base
            intArrayOf(0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1).forEach { u1(it) }
            u1(0) // no directories
            string("hand.c").u1(0).u1(0).u1(0)
            u1(0)
        }
        val program = Bytes().apply {
            for (sequence in sequences) {
                u1(0).u1(5).u1(2).u4(sequence.address)
                var address = sequence.address
                var line = 1
                for ((rowAddress, rowLine) in sequence.rows) {
                    u1(2).uleb(rowAddress - address)
                    u1(3).sleb((rowLine - line).toLong())
                    u1(1)
                    address = rowAddress
                    line = rowLine
                }
                u1(2).uleb(1)
                u1(0).u1(1).u1(1)
            }
        }
        u4((2 + 4 + header.size + program.size).toLong())
        u1(4).u1(0).u4(header.size.toLong())
        raw(header.toByteArray()).raw(program.toByteArray())
    }

    internal class Bytes {
        private val content = mutableListOf<Byte>()
        val size: Int get() = content.size

        fun u1(value: Int) = apply { content.add(value.toByte()) }
        fun u4(value: Long) = apply { repeat(4) { u1((value shr (8 * it)).toInt() and 0xff) } }
        fun raw(bytes: ByteArray) = apply { bytes.forEach { content.add(it) } }
        fun string(value: String) = raw(value.encodeToByteArray()).u1(0)

        fun uleb(value: Long): Bytes = apply {
            var rest = value
            while (rest >= 0x80) {
                u1((rest and 0x7f).toInt() or 0x80)
                rest = rest ushr 7
            }
            u1(rest.toInt())
        }

        fun sleb(value: Long): Bytes = apply {
            var rest = value
            while (rest !in -64..63) {
                u1((rest and 0x7f).toInt() or 0x80)
                rest = rest shr 7
            }
            u1((rest and 0x7f).toInt())
        }

        fun section(id: Int, write: Bytes.() -> Unit) {
            val section = Bytes().apply(write)
            u1(id).uleb(section.size.toLong()).raw(section.toByteArray())
        }

        fun customSection(name: String, section: Bytes) = section(0) {
            u1(name.length).raw(name.encodeToByteArray()).raw(section.toByteArray())
        }

        fun toByteArray(): ByteArray = content.toByteArray()
    }
}
