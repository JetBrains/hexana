package org.jetbrains.hexana.shared

/**
 * Inline copies of the memory64 fixtures. The source of truth is
 * `wasmParser/src/commonTest/resources/memory64/<name>.wasm`, built from the `.wat` next to it with `wasm-tools parse`.
 * This module's commonTest cannot read wasmParser's resources on JS/wasmJs (and binaryProvider's commonTest copy is
 * not visible here), so the bytes are copied as hex; `Memory64FixturesSyncTest` (jvmTest) checks them byte for byte.
 *
 * Regenerate after a fixture change with `od -An -v -tx1 <file>.wasm | tr -d ' \n'` (or `xxd -p <file>.wasm | tr -d '\n'`).
 */
internal object Memory64Fixtures {

    /** `memory64-limits.wat`: i64 memories/tables, defined and imported, shared + i64, pagesize + i64. */
    val LIMITS: ByteArray = hex(
        "0061736d01000000021d0203656e76056d656d36340207010203656e76057461623634017004010405017005020a05090304010101" +
            "020c0100",
    )

    /** `memory64-memarg.wat`: mixed i64 (memory 0) / i32 (memory 1) module with memidx memargs and i64 data offsets. */
    val MEMARG: ByteArray = hex(
        "0061736d0100000001040160000003020100050502040100010a31012f004200280285808080101a41004207374301084100fe1042" +
            "01081a4100fd004401101a3f001a3f011a420140001a0b0b1502004280808080100b02686900421042207c0b0178000b046e616d" +
            "65010401000166",
    )

    /** `table64-dispatch.wat`: i64 table, i64 element offset, `i64.const 2; call_indirect`. */
    val TABLE64_DISPATCH: ByteArray = hex(
        "0061736d01000000010401600000030403000000040401700404090a01020042010b000200010a0f0302000b02000b070042021100" +
            "000b001c046e616d65010f03000161010162020663616c6c6572040401000174",
    )

    /** `memory64-stack.wat`: mixed i64/i32 memories, memory.size/grow on both, no atomic or SIMD ops. */
    val STACK: ByteArray = hex(
        "0061736d0100000001040160000003020100050502040100010a1a01180042002802041a3f001a3f011a420140001a410140011a0b" +
            "000b046e616d65010401000166",
    )

    /** `memory64-imported.wat`: imported i64 (0) and i32 (1) memories, defined i32 (2) and i64 (3) ones, `i64.add128`. */
    val IMPORTED: ByteArray = hex(
        "0061736d0100000001040160000002210303656e760166000003656e760362696702040103656e7605736d616c6c02000103020100" +
            "050502000104010a160114003f013f023f0042003f034200fc131a1a1a1a0b000b046e616d65010401010166",
    )

    /**
     * Hand-built import records for the stub generator (not a committed file, so not sync-checked). Same bytes as
     * `wasm-tools parse` of
     * `(module (import "env" "big" (memory i64 1 0x100000000)) (import "env" "small" (memory 1 (pagesize 1))))`,
     * which `wasm-tools validate --features all` accepts: an i64 max above the Int range, and an i32 page size.
     */
    val STUB_IMPORTS: ByteArray = hex(
        "0061736d01000000021f0203656e7603626967020501808080801003656e7605736d616c6c02080100",
    )

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
