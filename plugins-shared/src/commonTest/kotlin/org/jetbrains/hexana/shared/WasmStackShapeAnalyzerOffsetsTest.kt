package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Offsets of two-byte, offset-less singletons (`0xFC` saturating truncations, `0xFB` GC singletons) and of
 * the offset-less instructions before them. Ground truth is the byte layout below (modules built with the
 * embedded `wat2wasm`, offsets read from the bytes).
 */
class WasmStackShapeAnalyzerOffsetsTest {

    private object Fixtures {
        private fun hex(s: String): ByteArray =
            s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * `(module (func (param f32) (result i32) local.get 0 f32.neg i32.trunc_sat_f32_s i32.eqz))`
         * ```
         * 0x19 20 00    local.get 0
         * 0x1b 8c       f32.neg
         * 0x1c fc 00    i32.trunc_sat_f32_s
         * 0x1e 45       i32.eqz
         * 0x1f 0b       end
         * ```
         */
        val truncSat: ByteArray = hex("0061736d0100000001060160017d017f030201000a0a01080020008cfc00450b")

        /**
         * `(module (func (param i32) (result i32) local.get 0 ref.i31 i31.get_s))`
         * ```
         * 0x19 20 00    local.get 0
         * 0x1b fb 1c    ref.i31
         * 0x1d fb 1d    i31.get_s
         * 0x1f 0b       end
         * ```
         */
        val i31: ByteArray = hex("0061736d0100000001060160017f017f030201000a0a0108002000fb1cfb1d0b")
    }

    private fun analyzer(bytes: ByteArray): WasmStackShapeAnalyzer =
        assertNotNull(WasmStackShapeAnalyzer.create(bytes.toCommonByteBuffer()), "module must index")

    private fun okSlots(result: WasmStackShapeResult): List<WasmSymbolicStackSlot> =
        assertIs<WasmStackShapeResult.Ok>(result, "expected Ok, got ${(result as? WasmStackShapeResult.Unavailable)?.reason}").slots

    // T13
    @Test
    fun `trunc_sat and preceding singleton offsets`() {
        val a = analyzer(Fixtures.truncSat)

        val atNeg = okSlots(a.stackAt(0x1b))
        assertEquals(listOf("local 0"), atNeg.map { it.provenance }, "before f32.neg")

        val atTrunc = okSlots(a.stackAt(0x1c))
        assertEquals(listOf("f32"), atTrunc.map { it.type }, "before i32.trunc_sat_f32_s")
        assertEquals(listOf("f32.neg @0x1b"), atTrunc.map { it.provenance })

        val atEqz = okSlots(a.stackAt(0x1e))
        assertEquals(listOf("i32"), atEqz.map { it.type }, "before i32.eqz")
        assertEquals(listOf("i32.trunc_sat_f32_s @0x1c"), atEqz.map { it.provenance })

        assertIs<WasmStackShapeResult.Unavailable>(a.stackAt(0x1d), "the sub-opcode byte is mid-instruction")
    }

    // T19: the shared disassembly uses the same offset deduction.
    @Test
    fun `disassembly rows carry the real trunc_sat offsets`() {
        val index = assertNotNull(WasmDisassemblyIndex.create(Fixtures.truncSat.toCommonByteBuffer()))
        val rows = index.disassembleFunction(0)
        assertEquals(listOf(0x19, 0x1b, 0x1c, 0x1e, 0x1f), rows.map { it.offset }, rows.toString())
    }

    // T14
    @Test
    fun `gc singleton offset`() {
        val a = analyzer(Fixtures.i31)

        val atRefI31 = okSlots(a.stackAt(0x1b))
        assertEquals(listOf("i32"), atRefI31.map { it.type }, "before ref.i31")
        assertEquals(listOf("local 0"), atRefI31.map { it.provenance })

        // GC instructions have no stack effect in the interpreter: a recorded limit, not an offset mismatch.
        val atGet = assertIs<WasmStackShapeResult.Unavailable>(a.stackAt(0x1d))
        assertTrue("unsupported instruction" in atGet.reason, atGet.reason)
        assertFalse("offset" in atGet.reason, atGet.reason)
    }
}
