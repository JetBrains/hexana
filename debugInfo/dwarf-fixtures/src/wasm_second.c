// Second unit of c-dwarf5-two-units.wasm, see README.md. "widen" is compiled into both functions below.
extern volatile int ticks;

static inline __attribute__((always_inline)) int widen(int base) {
  int doubled = base * 2;
  return doubled + ticks;
}

__attribute__((noinline)) int add_twice(int first, int bonus) {
  int twice = widen(first);
  ticks = twice;
  return twice + bonus;
}

__attribute__((noinline)) int add_thrice(int second, int extra) {
  int thrice = widen(second) + second;
  ticks = thrice;
  return thrice + extra;
}
