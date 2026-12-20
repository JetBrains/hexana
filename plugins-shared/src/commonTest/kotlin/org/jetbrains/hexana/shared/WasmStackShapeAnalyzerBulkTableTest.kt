package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * The operand-stack analyzer follows bulk-memory, table and basic reference instructions with their
 * spec stack effects instead of stopping at the first one.
 */
class WasmStackShapeAnalyzerBulkTableTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * Built with the embedded `wat2wasm` from:
         * ```
         * (module
         *   (memory 1)
         *   (table $t 1 funcref)
         *   (table $t2 1 funcref)
         *   (func $f)
         *   (data $d "ab")
         *   (elem $e func $f)
         *   (func (param i32)
         *     i32.const 0 i32.const 0 i32.const 0 memory.copy
         *     i32.const 0 i32.const 0 i32.const 0 memory.fill
         *     i32.const 0 i32.const 0 i32.const 0 memory.init $d
         *     data.drop $d
         *     i32.const 0 table.get $t drop
         *     i32.const 0 ref.null func table.set $t
         *     table.size $t drop
         *     ref.null func i32.const 1 table.grow $t drop
         *     i32.const 0 ref.null func i32.const 0 table.fill $t
         *     i32.const 0 i32.const 0 i32.const 0 table.copy $t $t2
         *     i32.const 0 i32.const 0 i32.const 0 table.init $t $e
         *     elem.drop $e
         *     ref.null func ref.is_null drop
         *     ref.func $f drop
         *     local.get 0 drop))
         * ```
         * Function 1 body (offsets are module-absolute):
         * ```
         * 0x37 41 00, 0x39 41 00, 0x3b 41 00    i32.const 0 x3
         * 0x3d fc 0a 00 00                      memory.copy
         * 0x41 41 00, 0x43 41 00, 0x45 41 00
         * 0x47 fc 0b 00                         memory.fill
         * 0x4a 41 00, 0x4c 41 00, 0x4e 41 00
         * 0x50 fc 08 00 00                      memory.init 0
         * 0x54 fc 09 00                         data.drop 0
         * 0x57 41 00                            i32.const 0
         * 0x59 25 00                            table.get 0
         * 0x5b 1a                               drop
         * 0x5c 41 00                            i32.const 0
         * 0x5e d0 70                            ref.null func
         * 0x60 26 00                            table.set 0
         * 0x62 fc 10 00                         table.size 0
         * 0x65 1a                               drop
         * 0x66 d0 70                            ref.null func
         * 0x68 41 01                            i32.const 1
         * 0x6a fc 0f 00                         table.grow 0
         * 0x6d 1a                               drop
         * 0x6e 41 00, 0x70 d0 70, 0x72 41 00    i32.const 0, ref.null func, i32.const 0
         * 0x74 fc 11 00                         table.fill 0
         * 0x77 41 00, 0x79 41 00, 0x7b 41 00
         * 0x7d fc 0e 00 01                      table.copy 0 1
         * 0x81 41 00, 0x83 41 00, 0x85 41 00
         * 0x87 fc 0c 00 00                      table.init 0 0
         * 0x8b fc 0d 00                         elem.drop 0
         * 0x8e d0 70                            ref.null func
         * 0x90 d1                               ref.is_null
         * 0x91 1a                               drop
         * 0x92 d2 00                            ref.func 0
         * 0x94 1a                               drop
         * 0x95 20 00                            local.get 0
         * 0x97 1a                               drop
         * 0x98 0b                               end
         * ```
         */
        val bulk: ByteArray = hex(
            "0061736d0100000001080260000060017f0003030200010407027000017000010503010001090501010001000c01010a68" +
                "0202000b6300410041004100fc0a0000410041004100fc0b00410041004100fc080000fc0900410025001a4100d070" +
                "2600fc10001ad0704101fc0f001a4100d0704100fc1100410041004100fc0e0001410041004100fc0c0000fc0d00d0" +
                "70d11ad2001a20001a0b0b0501010261620021046e616d6501040100016605080200017401027432080401000165090401000164"
        )

        /** Every instruction offset of function 1, plus its closing `end` (0x98). */
        val allOffsets = listOf(
            0x37, 0x39, 0x3b, 0x3d, 0x41, 0x43, 0x45, 0x47, 0x4a, 0x4c, 0x4e, 0x50, 0x54,
            0x57, 0x59, 0x5b, 0x5c, 0x5e, 0x60, 0x62, 0x65, 0x66, 0x68, 0x6a, 0x6d,
            0x6e, 0x70, 0x72, 0x74, 0x77, 0x79, 0x7b, 0x7d, 0x81, 0x83, 0x85, 0x87, 0x8b,
            0x8e, 0x90, 0x91, 0x92, 0x94, 0x95, 0x97, 0x98,
        )
    }

    private fun analyzer(): WasmStackShapeAnalyzer =
        assertNotNull(WasmStackShapeAnalyzer.create(Fixtures.bulk.toCommonByteBuffer()), "module must index")

    private fun okSlots(a: WasmStackShapeAnalyzer, offset: Int): List<WasmSymbolicStackSlot> {
        val result = a.stackAt(offset)
        return assertIs<WasmStackShapeResult.Ok>(
            result,
            "expected Ok at 0x${offset.toString(16)}, got ${(result as? WasmStackShapeResult.Unavailable)?.reason}",
        ).slots
    }

    private fun types(a: WasmStackShapeAnalyzer, offset: Int) = okSlots(a, offset).map { it.type }

    // T15
    @Test
    fun `every offset resolves`() {
        val a = analyzer()
        val unavailable = Fixtures.allOffsets.mapNotNull { offset ->
            (a.stackAt(offset) as? WasmStackShapeResult.Unavailable)?.let { "0x${offset.toString(16)}: ${it.reason}" }
        }
        assertEquals(emptyList(), unavailable)
    }

    // T16
    @Test
    fun `stack effects`() {
        val a = analyzer()
        val threeI32 = listOf("i32", "i32", "i32")

        // memory.copy / memory.fill / memory.init pop d, s|val, n and push nothing.
        assertEquals(threeI32, types(a, 0x3d), "before memory.copy")
        assertEquals(emptyList(), types(a, 0x41), "after memory.copy")
        assertEquals(threeI32, types(a, 0x47), "before memory.fill")
        assertEquals(emptyList(), types(a, 0x4a), "after memory.fill")
        assertEquals(threeI32, types(a, 0x50), "before memory.init")
        assertEquals(emptyList(), types(a, 0x54), "after memory.init")
        assertEquals(emptyList(), types(a, 0x57), "after data.drop")

        // table.get pops i and pushes a ref.
        assertEquals(listOf("i32"), types(a, 0x59), "before table.get")
        val afterGet = okSlots(a, 0x5b)
        assertEquals(listOf("ref"), afterGet.map { it.type }, "after table.get")
        assertEquals(listOf("table.get @0x59"), afterGet.map { it.provenance })

        // table.set pops i and v.
        assertEquals(listOf("i32", "ref"), types(a, 0x60), "before table.set")
        assertEquals(emptyList(), types(a, 0x62), "after table.set")

        // table.size pushes an i32.
        val afterSize = okSlots(a, 0x65)
        assertEquals(listOf("i32"), afterSize.map { it.type }, "after table.size")
        assertEquals(listOf("table.size @0x62"), afterSize.map { it.provenance })

        // table.grow pops init and n, pushes the old size.
        assertEquals(listOf("ref", "i32"), types(a, 0x6a), "before table.grow")
        val afterGrow = okSlots(a, 0x6d)
        assertEquals(listOf("i32"), afterGrow.map { it.type }, "after table.grow")
        assertEquals(listOf("table.grow @0x6a"), afterGrow.map { it.provenance })

        // table.fill pops i, v, n.
        assertEquals(listOf("i32", "ref", "i32"), types(a, 0x74), "before table.fill")
        assertEquals(emptyList(), types(a, 0x77), "after table.fill")

        // table.copy / table.init pop three i32, elem.drop pops nothing.
        assertEquals(threeI32, types(a, 0x7d), "before table.copy")
        assertEquals(emptyList(), types(a, 0x81), "after table.copy")
        assertEquals(threeI32, types(a, 0x87), "before table.init")
        assertEquals(emptyList(), types(a, 0x8b), "after table.init")
        assertEquals(emptyList(), types(a, 0x8e), "after elem.drop")

        // ref.null pushes a ref, ref.is_null turns it into an i32.
        val afterNull = okSlots(a, 0x90)
        assertEquals(listOf("ref"), afterNull.map { it.type }, "after ref.null")
        assertEquals(listOf("ref.null @0x8e"), afterNull.map { it.provenance })
        val afterIsNull = okSlots(a, 0x91)
        assertEquals(listOf("i32"), afterIsNull.map { it.type }, "after ref.is_null")
        assertEquals(listOf("ref.is_null @0x90"), afterIsNull.map { it.provenance })

        // ref.func pushes a ref.
        val afterFunc = okSlots(a, 0x94)
        assertEquals(listOf("ref"), afterFunc.map { it.type }, "after ref.func")
        assertEquals(listOf("ref.func @0x92"), afterFunc.map { it.provenance })

        assertEquals(listOf("local 0"), okSlots(a, 0x97).map { it.provenance }, "before the last drop")
        assertEquals(emptyList(), types(a, 0x98), "closing end")
    }
}
