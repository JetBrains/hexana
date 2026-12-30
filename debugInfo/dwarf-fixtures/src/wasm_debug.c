// Source of the wasm32 fixtures, see README.md. Line numbers are used there: "add" must start its first statement on line 20.
enum Level { LEVEL_LOW = -5, LEVEL_HIGH = 7 };

volatile int ticks = 3;
int limit = 40;

static inline __attribute__((always_inline)) int scale(int value) {
  int factor = value * 3;
  return factor + ticks;
}

// Nobody calls this function, so wasm-ld drops its code. Its debug info stays and covers the address range of "add".
__attribute__((noinline)) int removed_by_linker(int ghost_input, int ghost_step) {
  int ghost_sum = ghost_input;
  ticks = ghost_sum + 1; ticks = ghost_sum * ghost_step; ticks = ghost_sum - 7; ticks = ticks * ghost_step; ticks = ticks + 11;
  ticks = ghost_sum + 2; ticks = ghost_sum ^ ghost_step; ticks = ghost_sum - 9; ticks = ticks ^ ghost_step; ticks = ticks + 13;
  return ghost_sum + ticks;
}
__attribute__((noinline)) int add(int left, int right) {
  int sum = left + right;
  ticks = sum;
  return sum;
}

__attribute__((noinline)) int mix(int seed, int count) {
  int total = 1;
  for (int step = 0; step < count; step++) {
    total = total * 3 + ticks;
  }
  ticks = total;
  return total + seed;
}

__attribute__((noinline)) int classify(enum Level level, int amount) {
  int scaled = scale(amount);
  enum Level result = scaled > limit ? LEVEL_HIGH : LEVEL_LOW;
  ticks = scaled;
  return result == level ? scaled : result;
}

#ifdef WITH_SECOND_UNIT
int add_twice(int first, int bonus);
int add_thrice(int second, int extra);
#endif

void _start(void) {
  int added = add(2, 5);
  int mixed = mix(added, 4);
  int classified = classify(LEVEL_LOW, mixed);
#ifdef WITH_SECOND_UNIT
  classified += add_twice(6, 1);
  classified += add_thrice(8, 2);
#endif
  limit = classified;
}
