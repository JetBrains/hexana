;; Wide-arithmetic op inside a nested block: proves WasmProposalDetector recurses into block bodies.
;; Regenerate: wasm-tools parse wide_arithmetic_nested.wat -o wide_arithmetic_nested.wasm
;; Validate:   wasm-tools validate --features all wide_arithmetic_nested.wasm
(module
  (func (export "nested") (param $a i64) (param $b i64) (result i64 i64)
    (block (result i64 i64)
      local.get $a
      local.get $b
      i64.mul_wide_u)))
