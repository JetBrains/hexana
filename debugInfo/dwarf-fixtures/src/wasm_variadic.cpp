// Source of cpp-dwarf4-variadic.wasm: a parameter pack gives DW_TAG_GNU_template_parameter_pack (0x4107).
volatile int total = 0;

template <typename... Values>
__attribute__((noinline)) int sum_all(Values... values) {
  int sum = 0;
  ((sum += values), ...);
  return sum;
}

__attribute__((noinline)) int plain_product(int left, int right) {
  int product = left * right;
  return product;
}

extern "C" void _start() {
  total = sum_all(1, 2, 3) + plain_product(4, 5);
}
