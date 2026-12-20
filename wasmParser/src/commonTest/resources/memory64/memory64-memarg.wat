;; A module that mixes a 64-bit memory (0) and a 32-bit memory (1).
;; memarg offset above 2^32, memargs with an explicit memory index (MVP, atomic, SIMD),
;; memory.size / memory.grow per memory, and i64 data segment offsets (plain and extended const).
;; Build: wasm-tools parse memory64-memarg.wat -o memory64-memarg.wasm
;; Check: wasm-tools validate --features all memory64-memarg.wasm
(module
  (memory i64 1)
  (memory 1)
  (func $f
    i64.const 0
    i32.load offset=0x100000005
    drop
    i32.const 0
    i64.const 7
    i64.store 1 offset=8
    i32.const 0
    i32.atomic.load 1 offset=8
    drop
    i32.const 0
    v128.load 1 offset=16
    drop
    memory.size 0
    drop
    memory.size 1
    drop
    i64.const 1
    memory.grow 0
    drop)
  (data (memory 0) (i64.const 0x100000000) "hi")
  (data (memory 0) (offset (i64.add (i64.const 0x10) (i64.const 0x20))) "x"))
