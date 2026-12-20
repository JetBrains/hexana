;; Canon section fixture: one canonical definition per current Binary.md canon opcode that wasm-tools can emit.
;; Opcodes 0x28..0x2d (wasm-tools 1.245.1 still uses the pre-96da1d4 thread.* names), 0x2e/0x2f
;; (forward), 0x40..0x42 (shared-everything threads), the legacy 0x07/0x08 and the legacy
;; cancellable byte are covered by hand bytes in CanonSectionTest.
(component
  (core module $m
    (memory (export "mem") 1)
    (table (export "tab") 1 funcref)
    (func (export "f") (param i32) (result i32) local.get 0)
    (func (export "realloc") (param i32 i32 i32 i32) (result i32) i32.const 0)
    (func (export "post") (param i32))
    (func (export "cb") (param i32 i32 i32) (result i32) i32.const 0)
    (func (export "dtor") (param i32))
  )
  (core instance $i (instantiate $m))
  (alias core export $i "mem" (core memory $mem))
  (alias core export $i "tab" (core table $tab))
  (alias core export $i "f" (core func $f))
  (alias core export $i "realloc" (core func $realloc))
  (alias core export $i "post" (core func $post))
  (alias core export $i "cb" (core func $cb))
  (alias core export $i "dtor" (core func $dtor))
  (core type $ct (func (param i32)))

  (type $r (resource (rep i32) (dtor (func $dtor))))
  (type $ft (func (param "x" u32) (result u32)))
  (type $st (stream u8))
  (type $fu (future u32))
  (import "g" (func $g (type $ft)))

  ;; 0x00 lift (all eight canonopts in one entry is not valid; split across lifts)
  (func (type $ft) (canon lift (core func $f)))
  (func (type $ft) (canon lift (core func $f) (memory $mem) (realloc (func $realloc))
    string-encoding=utf16 (post-return (func $post))))
  (func (type $ft) (canon lift (core func $f) async (callback (func $cb))))
  ;; 0x01 lower
  (core func (canon lower (func $g) (memory $mem) string-encoding=latin1+utf16))
  ;; 0x02..0x04 resources
  (core func (canon resource.new $r))
  (core func (canon resource.drop $r))
  (core func (canon resource.rep $r))
  ;; 0x05 .. 0x06
  (core func (canon task.cancel))
  (core func (canon subtask.cancel async))
  ;; 0x09 task.return
  (core func (canon task.return (result u32) (memory $mem)))
  ;; 0x0a 0x0b context
  (core func (canon context.get i32 0))
  (core func (canon context.set i32 0))
  ;; 0x0c thread.yield
  (core func (canon thread.yield))
  ;; 0x0d subtask.drop
  (core func (canon subtask.drop))
  ;; stream 0x0e..0x14
  (core func (canon stream.new $st))
  (core func (canon stream.read $st async (memory $mem)))
  (core func (canon stream.write $st (memory $mem)))
  (core func (canon stream.cancel-read $st async))
  (core func (canon stream.cancel-write $st))
  (core func (canon stream.drop-readable $st))
  (core func (canon stream.drop-writable $st))
  ;; future 0x15..0x1b
  (core func (canon future.new $fu))
  (core func (canon future.read $fu (memory $mem)))
  (core func (canon future.write $fu async (memory $mem)))
  (core func (canon future.cancel-read $fu))
  (core func (canon future.cancel-write $fu async))
  (core func (canon future.drop-readable $fu))
  (core func (canon future.drop-writable $fu))
  ;; error-context 0x1c..0x1e
  (core func (canon error-context.new (memory $mem) string-encoding=utf8))
  (core func (canon error-context.debug-message (memory $mem) (realloc (func $realloc))))
  (core func (canon error-context.drop))
  ;; waitable 0x1f..0x23
  (core func (canon waitable-set.new))
  (core func (canon waitable-set.wait (memory $mem)))
  (core func (canon waitable-set.poll (memory $mem)))
  (core func (canon waitable-set.drop))
  (core func (canon waitable.join))
  ;; backpressure 0x24 0x25
  (core func (canon backpressure.inc))
  (core func (canon backpressure.dec))
  ;; threads 0x26..0x2d
  (core func (canon thread.index))
  (core func (canon thread.new-indirect $ct (table $tab)))
)
