;; Imports the interface `x:y/f`; exports `wasi:cli/run@0.2.0`. Composes with provider.wat.
;; After a change, rebuild the .wasm file: wasm-tools parse consumer.wat -o consumer.wasm
(component
  (import "x:y/f" (instance $x (export "get" (func (result u32)))))
  (core func $get (canon lower (func $x "get")))
  (core module $m
    (import "host" "get" (func $get (result i32)))
    (func (export "run") (result i32) (call $get)))
  (core instance $i (instantiate $m (with "host" (instance (export "get" (func $get))))))
  (func $run (result (result)) (canon lift (core func $i "run")))
  (instance $r (export "run" (func $run)))
  (export "wasi:cli/run@0.2.0" (instance $r)))
