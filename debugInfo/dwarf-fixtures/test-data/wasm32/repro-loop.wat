(module
  (memory (export "memory") 1)
  (func $tick (param $n i32) (result i32)
    nop
    local.get $n
    i32.const 1
    i32.add)
  (func $spin (local $i i32)
    i32.const 200000000
    local.set $i
    loop $again
      local.get $i
      i32.const 1
      i32.sub
      local.tee $i
      br_if $again
    end)
  (func (export "_start") (local $n i32)
    nop
    loop $forever
      call $spin
      local.get $n
      call $tick
      local.set $n
      br $forever
    end))
