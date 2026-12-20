package org.jetbrains.hexana.wasm.memory64

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.tests.resourceAsByteBuffer
import org.jetbrains.hexana.wasm.WasmModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.opcodes.OpCode
import org.jetbrains.hexana.wasm.sections.WasmLimits
import kotlin.test.assertIs

/**
 * Test support for the memory64 fixtures in `src/commonTest/resources/memory64/`.
 *
 * Every `.wasm` there is built from the `.wat` next to it with `wasm-tools parse` (1.245.1) and checked with
 * `wasm-tools validate --features all`. These files are the single source of truth; binaryProvider and
 * plugins-shared keep inline hex copies guarded by their `Memory64FixturesSyncTest`.
 */
internal object Memory64Fixtures {
    const val LIMITS = "memory64/memory64-limits.wasm"
    const val MEMARG = "memory64/memory64-memarg.wasm"
    const val TABLE64_DISPATCH = "memory64/table64-dispatch.wasm"

    /**
     * Hand-written module: `(memory i64 1)` and one function
     * `i64.const 0; i32.load offset=18446744073709551615; drop; end`.
     * The offset is the 10-byte ULEB128 `ff ff ff ff ff ff ff ff ff 01` (2^64-1).
     * Identical to `wasm-tools parse` output for `(module (memory i64 1) (func i64.const 0
     * i32.load offset=0xffffffffffffffff drop))`, which `wasm-tools validate --features all` accepts.
     */
    val MAX_OFFSET_MODULE: ByteArray = bytes(
        0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
        0x01, 0x04, 0x01, 0x60, 0x00, 0x00, // type 0: () -> ()
        0x03, 0x02, 0x01, 0x00, // func 0: type 0
        0x05, 0x03, 0x01, 0x04, 0x01, // memory 0: i64, min 1
        0x0A, 0x13, 0x01, 0x11, 0x00, // code: 1 body, size 17, 0 locals
        0x42, 0x00, // i64.const 0
        0x28, 0x02, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01, // i32.load offset=2^64-1
        0x1A, // drop
        0x0B, // end
    )

    fun bytes(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }
}

internal class ParsedFixture(val buffer: CommonByteBuffer, val module: WasmModule) {
    /** Opcodes of the defined function [definedIndex] (code-section order). */
    fun functionOps(definedIndex: Int): List<OpCode> {
        val records = with(module.codeSection!!) { buffer.scan() }
        return records[definedIndex].opCodes
    }

    /** Limits of every defined memory, in memory-section order. */
    fun definedMemoryLimits(): List<WasmLimits<*>> =
        with(module.memorySection!!) { buffer.scan() }.map { it.limits }
}

internal suspend fun parseFixture(resource: String): ParsedFixture = parseBytes(resourceAsByteBuffer(resource))

internal fun parseBytes(bytes: ByteArray): ParsedFixture = parseBytes(bytes.toCommonByteBuffer())

internal fun parseBytes(buffer: CommonByteBuffer): ParsedFixture {
    val result = WasmParser().parse(buffer)
    assertIs<WasmParseSuccess>(result)
    val module = result.wasmModule
    assertIs<WasmModule>(module)
    return ParsedFixture(buffer, module)
}
