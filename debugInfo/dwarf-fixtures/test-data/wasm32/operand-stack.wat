(module
  (table 1 funcref)
  (memory (export "memory") 1)
  (data (i32.const 0) "hexana")
  (func $start (export "_start")
    i32.const 7
    nop
    i32.const 64
    i32.const 0
    i32.const 6
    memory.copy
    i32.const 0
    table.get 0
    ref.is_null
    i32.add
    f32.const 3.5
    f32.neg
    i32.trunc_sat_f32_s
    i32.add
    drop))
