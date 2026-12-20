;; Defined and imported 64-bit memories and tables,
;; shared + i64, custom page size + i64, and a plain 32-bit memory.
;; Build: wasm-tools parse memory64-limits.wat -o memory64-limits.wasm
;; Check: wasm-tools validate --features all memory64-limits.wasm
(module
  (import "env" "mem64" (memory i64 1 2 shared))
  (import "env" "tab64" (table i64 1 funcref))
  (memory i64 1)
  (memory 1 2)
  (memory i64 1 (pagesize 1))
  (table i64 2 10 funcref))
