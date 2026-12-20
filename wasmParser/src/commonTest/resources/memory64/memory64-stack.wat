;; Operand-stack types in a module that mixes a 64-bit memory (0) and a 32-bit memory (1).
;; No atomic or SIMD instructions: WasmStackShapeAnalyzer stops at those (WatMnemonics placeholders),
;; so memory64-memarg.wat cannot be used for the memory.size / memory.grow checks.
;; Build: wasm-tools parse memory64-stack.wat -o memory64-stack.wasm
;; Check: wasm-tools validate --features all memory64-stack.wasm
(module
  (memory i64 1)
  (memory 1)
  (func $f
    i64.const 0
    i32.load offset=4
    drop
    memory.size 0
    drop
    memory.size 1
    drop
    i64.const 1
    memory.grow 0
    drop
    i32.const 1
    memory.grow 1
    drop))
