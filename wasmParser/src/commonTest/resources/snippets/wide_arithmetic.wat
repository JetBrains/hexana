;; Wide-arithmetic proposal fixture (https://github.com/WebAssembly/wide-arithmetic).
;; Regenerate: wasm-tools parse wide_arithmetic.wat -o wide_arithmetic.wasm
;; Validate:   wasm-tools validate --features all wide_arithmetic.wasm
;; The body layout is a test contract (WideArithmeticInstructionTest, disassembly and stack-shape tests):
;; all four ops in one function, a 1-byte singleton right before and right after a wide op,
;; and an offset-carrying op (i64.const) right after the last wide op.
(module
  (func $wide (export "wide") (param $a i64) (param $b i64) (result i64)
    local.get $a local.get $b local.get $b local.get $a
    i64.add128        ;; [lo hi]
    i64.add           ;; [s]            1-byte singleton right AFTER a wide op
    local.get $b local.get $a local.get $b local.get $a
    i64.add           ;; [s b a b+a]    1-byte singleton right BEFORE a wide op
    i64.sub128        ;; [lo hi]
    i64.mul_wide_s    ;; [lo hi]
    i64.mul_wide_u    ;; [lo hi]
    i64.const 42      ;; offset-carrying op right after the last wide op
    i64.add           ;; [lo hi+42]
    i64.xor))         ;; [r]
