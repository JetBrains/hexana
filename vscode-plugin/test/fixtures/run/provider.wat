;; Exports the interface `x:y/f` that consumer.wat imports.
;; After a change, rebuild the .wasm file: wasm-tools parse provider.wat -o provider.wasm
(component
  (core module $m (func (export "get") (result i32) (i32.const 0)))
  (core instance $i (instantiate $m))
  (func $get (result u32) (canon lift (core func $i "get")))
  (instance $x (export "get" (func $get)))
  (export "x:y/f" (instance $x)))
