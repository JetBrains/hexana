// WASI command for wasmtime and WAMR: ticks once per second, forever.
#include <stdio.h>
#include <unistd.h>

int tick(int i);

int main(void) {
    for (int i = 0;; i++) {
        int steps = tick(i);
        printf("tick %d: collatz(%d) took %d steps\n", i, 27 + i, steps);
        fflush(stdout);
        sleep(1);
    }
}
