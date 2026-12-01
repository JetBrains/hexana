// The code you debug. Freestanding (no libc, no imports), so the very same
// function runs under wasmtime, WAMR, Node.js and Chrome.

#define EXPORT(name) __attribute__((export_name(name)))

// How many Collatz steps it takes for n to reach 1.
static int collatz_steps(int n) {
    int steps = 0;
    while (n != 1) {
        if (n % 2 == 0) {
            n = n / 2;
        } else {
            n = 3 * n + 1;              // BREAKPOINT B: hit many times per tick
        }
        steps++;
    }
    return steps;
}

// Called once per second by every runner.
EXPORT("tick")
int tick(int i) {
    int start = 27 + i;
    int steps = collatz_steps(start);   // BREAKPOINT A: once per tick; inspect i, start
    return steps;
}
