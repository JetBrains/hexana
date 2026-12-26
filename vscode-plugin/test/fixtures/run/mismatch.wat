;; provider.wat with u64 instead of u32: valid and readable, but the composer rejects it for consumer.wat.
;; After a change, rebuild the .wasm file: wasm-tools parse mismatch.wat -o mismatch.wasm
(component
  (core module $m (func (export "get") (result i64) (i64.const 0)))
  (core instance $i (instantiate $m))
  (func $get (result u64) (canon lift (core func $i "get")))
  (instance $x (export "get" (func $get)))
  (export "x:y/f" (instance $x)))
