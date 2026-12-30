// Included by wasm_header.c, see README.md. "clamp" is compiled from this file.
static __attribute__((noinline)) int clamp(int value, int limit) {
  int result = value;
  if (result > limit) {
    result = limit;
  }
  return result;
}
