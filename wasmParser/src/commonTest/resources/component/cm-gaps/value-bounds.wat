(component
  (type $t0 (list u8))
  (type $t1 (list u32))
  (type $t2 (list string))
  (type $f (func (param "x" u32)))
  (type (component
    (import "cv" (value string))
    (export "cw" (value u32))
  ))
  (type (instance
    (export "ix" (value string))
  ))
  (import "v" (value $v string))
  (import "r" (value $r (type $t2)))
  (import "f" (func (type $f)))
  (export "w" (value $v) (value string))
  (export "q" (value $r))
)
