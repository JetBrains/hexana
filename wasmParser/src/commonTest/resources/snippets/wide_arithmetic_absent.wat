;; Negative fixture for wide-arithmetic detection: same shape as wide_arithmetic.wat,
;; but the four wide ops are replaced by MVP i64 arithmetic so the module stays valid.
;; Regenerate: wasm-tools parse wide_arithmetic_absent.wat -o wide_arithmetic_absent.wasm
(module
  (func $wide (export "wide") (param $a i64) (param $b i64) (result i64)
    local.get $a local.get $b local.get $b local.get $a
    i64.add i64.add i64.add   ;; [s]
    local.get $b local.get $a local.get $b local.get $a
    i64.add                   ;; [s b a b+a]
    i64.sub i64.sub i64.sub   ;; [r]
    local.get $a
    i64.mul                   ;; [r]
    i64.const 42
    i64.add))
