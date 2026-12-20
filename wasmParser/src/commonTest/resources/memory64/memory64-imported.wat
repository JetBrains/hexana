;; Memory index space with imports: an i64 (0) and an i32 (1) imported memory, then a defined i32 (2) and i64 (3) one.
;; The function import in front must not shift the memory indices. The address types feed a wide-arithmetic op.
;; Build: wasm-tools parse memory64-imported.wat -o memory64-imported.wasm
;; Check: wasm-tools validate --features all memory64-imported.wasm
(module
  (import "env" "f" (func))
  (import "env" "big" (memory i64 1))
  (import "env" "small" (memory 1))
  (memory 1)
  (memory i64 1)
  (func $f
    memory.size 1
    memory.size 2
    memory.size 0
    i64.const 0
    memory.size 3
    i64.const 0
    i64.add128
    drop
    drop
    drop
    drop))
