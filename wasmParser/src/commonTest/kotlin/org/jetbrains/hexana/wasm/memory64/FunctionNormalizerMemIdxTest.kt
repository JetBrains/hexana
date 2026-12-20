package org.jetbrains.hexana.wasm.memory64

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.analysis.diff.match.FunctionNormalizer
import org.jetbrains.hexana.wasm.opcodes.OpCode
import org.jetbrains.hexana.wasm.opcodes.parseOpCodes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The diff normalizer hashes the memory index of a memarg.
 *
 * Bodies are decoded from bytes:
 * - implicit memory 0: `i32.const 0; i32.load; drop; end` = `41 00 28 02 00 1a 0b`
 * - explicit memory 1: `i32.const 0; i32.load 1; drop; end` = `41 00 28 42 01 00 1a 0b`
 * - explicit memory 0: `41 00 28 42 00 00 1a 0b` (same instruction as the implicit form)
 *
 * [GOLDEN_MEMIDX0_HASH] was computed before memory indices were hashed (commit 77856c4fc), with a fresh
 * [FunctionNormalizer], 0 params, 0 results, seed 0 and the empty context. It pins that memIdx-0 code keeps its hash,
 * so existing diff results do not move.
 */
class FunctionNormalizerMemIdxTest {

    private fun ops(vararg b: Int): List<OpCode> = Memory64Fixtures.bytes(*b).toCommonByteBuffer().parseOpCodes()

    private val implicitMem0 = intArrayOf(0x41, 0x00, 0x28, 0x02, 0x00, 0x1A, 0x0B)
    private val explicitMem1 = intArrayOf(0x41, 0x00, 0x28, 0x42, 0x01, 0x00, 0x1A, 0x0B)
    private val explicitMem0 = intArrayOf(0x41, 0x00, 0x28, 0x42, 0x00, 0x00, 0x1A, 0x0B)

    @Test
    fun `functions differing only in memidx hash differently`() {
        val normalizer = FunctionNormalizer()
        val h0 = normalizer.normalize(ops(*implicitMem0), 0, 0, 0L).hash
        val h1 = normalizer.normalize(ops(*explicitMem1), 0, 0, 0L).hash
        assertNotEquals(h0, h1, "i32.load on memory 0 and on memory 1 must not hash equal")
    }

    @Test
    fun `explicit memidx 0 hashes like the implicit form`() {
        val normalizer = FunctionNormalizer()
        val implicit = normalizer.normalize(ops(*implicitMem0), 0, 0, 0L).hash
        val explicit = normalizer.normalize(ops(*explicitMem0), 0, 0, 0L).hash
        assertEquals(implicit, explicit)
    }

    @Test
    fun `memidx 0 hash stays stable`() {
        val hash = FunctionNormalizer().normalize(ops(*implicitMem0), 0, 0, 0L).hash
        assertEquals(GOLDEN_MEMIDX0_HASH, hash)
    }

    private companion object {
        /** Measured on 77856c4fc by this test (`:wasmParser:jvmTest`), before any production change. */
        const val GOLDEN_MEMIDX0_HASH: Long = 5121446446131608241L
    }
}
