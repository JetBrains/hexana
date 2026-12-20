;; A 64-bit table with an i64-offset element segment and a call_indirect
;; whose table index is a constant i64.
;; Build: wasm-tools parse table64-dispatch.wat -o table64-dispatch.wasm
;; Check: wasm-tools validate --features all table64-dispatch.wasm
(module
  (type $t (func))
  (table i64 4 funcref)
  (func $a (type $t))
  (func $b (type $t))
  (elem (table 0) (i64.const 1) func $a $b)
  (func $caller
    i64.const 2
    call_indirect (type $t)))
