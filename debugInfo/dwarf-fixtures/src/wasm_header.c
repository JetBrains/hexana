// Source of c-dwarf5-header.wasm, see README.md.
#include "wasm_header.h"

volatile int ticks = 0;

void _start(void) {
  int clamped = clamp(9, 4);
  ticks = clamped;
}
