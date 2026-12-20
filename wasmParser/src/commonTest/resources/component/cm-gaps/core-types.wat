;; Core type section fixture: core type section entries (Binary.md core:deftype / core:moduletype).
(component
  (core type (func))
  (core type (sub (func)))
  (core type (func (param i32) (result i64)))
  (core type (module
    (import "m" "f" (func))
    (type (func (param i32)))
    (export "mem" (memory 1))
    (export "g" (global i32))
    (export "h" (func (type 0)))
  ))
)
