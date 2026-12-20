package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Typed function reference, `ref.eq` and exception-throwing instructions: the analyzer applies their stack
 * effects, and code after an unconditional transfer is reported as unreachable rather than unsupported.
 */
class WasmStackShapeAnalyzerRefTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * Built with the embedded `wat2wasm` from:
         * ```
         * (module
         *   (type $t (func (param i32) (result i64)))
         *   (tag $tag)
         *   (func $callee (type $t) i64.const 0)
         *   (elem declare func $callee)
         *   (func $eq (result i32) ref.null eq ref.null eq ref.eq)
         *   (func $nn (param funcref)
         *     local.get 0 ref.as_non_null drop
         *     (block $l local.get 0 br_on_null $l drop))
         *   (func $bnn (param funcref) (result funcref)
         *     local.get 0 br_on_non_null 0 i32.const 7 drop ref.null func)
         *   (func $cr (param (ref $t)) (result i32 i64)
         *     i32.const 9 i32.const 5 local.get 0 call_ref $t)
         *   (func $rcr (param (ref $t)) (result i64)
         *     i32.const 5 local.get 0 return_call_ref $t i64.const 1 drop)
         *   (func $th i32.const 1 drop throw $tag nop)
         *   (func $thr (param exnref) local.get 0 throw_ref nop))
         * ```
         * Bodies (module-absolute offsets):
         * ```
         * $eq   0x52 d0 6d ref.null eq; 0x54 d0 6d ref.null eq; 0x56 d3 ref.eq; 0x57 end
         * $nn   0x5a 20 00 local.get 0; 0x5c d4 ref.as_non_null; 0x5d 1a drop; 0x5e 02 40 block;
         *       0x60 20 00 local.get 0; 0x62 d5 00 br_on_null 0; 0x64 1a drop; 0x65 end; 0x66 end
         * $bnn  0x69 20 00 local.get 0; 0x6b d6 00 br_on_non_null 0; 0x6d 41 07 i32.const 7; 0x6f 1a drop;
         *       0x70 d0 70 ref.null func; 0x72 end
         * $cr   0x75 41 09 i32.const 9; 0x77 41 05 i32.const 5; 0x79 20 00 local.get 0; 0x7b 14 00 call_ref 0;
         *       0x7d end
         * $rcr  0x80 41 05 i32.const 5; 0x82 20 00 local.get 0; 0x84 15 00 return_call_ref 0;
         *       0x86 42 01 i64.const 1; 0x88 1a drop; 0x89 end
         * $th   0x8c 41 01 i32.const 1; 0x8e 1a drop; 0x8f 08 00 throw 0; 0x91 01 nop; 0x92 end
         * $thr  0x95 20 00 local.get 0; 0x97 0a throw_ref; 0x98 01 nop; 0x99 end
         * ```
         */
        val refs: ByteArray = hex(
            "0061736d0100000001270860017f017e6000006000017f60017000600170017060016400027f7e60016400017e600169" +
                "0003090800020304050601070d03010001090501030001000a5008040042000b0700d06dd06dd30b0e002000d41a" +
                "02402000d5001a0b0b0b002000d60041071ad0700b0a0041094105200014000b0b0041052000150042011a0b0800" +
                "41011a0800010b060020000a010b0045046e616d65012808000663616c6c65650102657102026e6e0303626e6e04" +
                "0263720503726372060274680703746872030601020100016c0404010001740b06010003746167"
        )
    }

    private fun analyzer(): WasmStackShapeAnalyzer =
        assertNotNull(WasmStackShapeAnalyzer.create(Fixtures.refs.toCommonByteBuffer()), "module must index")

    private fun okSlots(a: WasmStackShapeAnalyzer, offset: Int): List<WasmSymbolicStackSlot> {
        val result = a.stackAt(offset)
        return assertIs<WasmStackShapeResult.Ok>(
            result,
            "expected Ok at 0x${offset.toString(16)}, got ${(result as? WasmStackShapeResult.Unavailable)?.reason}",
        ).slots
    }

    private fun assertUnreachable(a: WasmStackShapeAnalyzer, offset: Int) {
        val result = assertIs<WasmStackShapeResult.Unavailable>(a.stackAt(offset), "at 0x${offset.toString(16)}")
        assertTrue("unreachable" in result.reason, "at 0x${offset.toString(16)}: ${result.reason}")
        assertFalse("unsupported" in result.reason, "at 0x${offset.toString(16)}: ${result.reason}")
    }

    // T17
    @Test
    fun `ref eq pops two refs and pushes an i32`() {
        val a = analyzer()
        assertEquals(listOf("ref", "ref"), okSlots(a, 0x56).map { it.type }, "before ref.eq")
        val atEnd = okSlots(a, 0x57)
        assertEquals(listOf("i32"), atEnd.map { it.type }, "after ref.eq")
        assertEquals(listOf("ref.eq @0x56"), atEnd.map { it.provenance })
    }

    // T17
    @Test
    fun `ref as_non_null and br_on_null keep the same slot`() {
        val a = analyzer()
        assertEquals(listOf("local 0"), okSlots(a, 0x5c).map { it.provenance }, "before ref.as_non_null")
        val afterAsNonNull = okSlots(a, 0x5d)
        assertEquals(listOf("ref"), afterAsNonNull.map { it.type }, "after ref.as_non_null")
        assertEquals(listOf("local 0"), afterAsNonNull.map { it.provenance }, "after ref.as_non_null")

        assertEquals(listOf("local 0"), okSlots(a, 0x62).map { it.provenance }, "before br_on_null")
        val afterBrOnNull = okSlots(a, 0x64)
        assertEquals(listOf("ref"), afterBrOnNull.map { it.type }, "after br_on_null")
        assertEquals(listOf("local 0"), afterBrOnNull.map { it.provenance }, "after br_on_null")
        assertEquals(emptyList(), okSlots(a, 0x66), "closing end of the function")
    }

    // T17
    @Test
    fun `br_on_non_null drops the ref on fall-through`() {
        val a = analyzer()
        assertEquals(listOf("local 0"), okSlots(a, 0x6b).map { it.provenance }, "before br_on_non_null")
        assertEquals(emptyList(), okSlots(a, 0x6d), "after br_on_non_null")
        assertEquals(listOf("ref"), okSlots(a, 0x72).map { it.type }, "closing end")
    }

    // T17: the function reference is popped first, then the parameters of type $t.
    @Test
    fun `call_ref pops the reference and params and pushes the results`() {
        val a = analyzer()
        assertEquals(listOf("i32", "i32", "ref"), okSlots(a, 0x7b).map { it.type }, "before call_ref")
        val atEnd = okSlots(a, 0x7d)
        assertEquals(listOf("i32", "i64"), atEnd.map { it.type }, "after call_ref")
        assertEquals(listOf("const 9", "call_ref @0x7b"), atEnd.map { it.provenance })
    }

    // T17
    @Test
    fun `return_call_ref throw and throw_ref end the reachable code`() {
        val a = analyzer()
        assertEquals(listOf("i32", "ref"), okSlots(a, 0x84).map { it.type }, "before return_call_ref")
        assertUnreachable(a, 0x86)

        assertEquals(emptyList(), okSlots(a, 0x8f), "before throw")
        assertUnreachable(a, 0x91)

        assertEquals(listOf("ref"), okSlots(a, 0x97).map { it.type }, "before throw_ref")
        assertUnreachable(a, 0x98)
    }
}
