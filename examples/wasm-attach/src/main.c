// WASI command for wasmtime and WAMR: ticks once per second, forever.
//
// Prints with write() rather than printf() and sleeps with WASI poll_oneoff
// rather than sleep(): both libc routes link wasi-sdk's prebuilt compiler-rt
// 128-bit builtins, whose DWARF carries the wasi-sdk build machine's paths.
#include <string.h>
#include <unistd.h>
#include <wasi/api.h>

int tick(int i);

static char *append(char *out, const char *s) {
    size_t n = strlen(s);
    memcpy(out, s, n);
    return out + n;
}

static char *append_int(char *out, int value) {
    char digits[12];
    int len = 0;
    unsigned u = value < 0 ? 0u - (unsigned)value : (unsigned)value;
    do {
        digits[len++] = (char)('0' + u % 10);
        u /= 10;
    } while (u != 0);
    if (value < 0) {
        *out++ = '-';
    }
    while (len > 0) {
        *out++ = digits[--len];
    }
    return out;
}

static void sleep_one_second(void) {
    __wasi_subscription_t subscription = {
        .u = {
            .tag = __WASI_EVENTTYPE_CLOCK,
            .u.clock = {.id = __WASI_CLOCKID_MONOTONIC, .timeout = 1000000000ull},
        },
    };
    __wasi_event_t event;
    __wasi_size_t events;
    (void)__wasi_poll_oneoff(&subscription, &event, 1, &events);
}

int main(void) {
    for (int i = 0;; i++) {
        int steps = tick(i);
        char line[80];
        char *p = append(line, "tick ");
        p = append_int(p, i);
        p = append(p, ": collatz(");
        p = append_int(p, 27 + i);
        p = append(p, ") took ");
        p = append_int(p, steps);
        p = append(p, " steps\n");
        write(STDOUT_FILENO, line, (size_t)(p - line));
        sleep_one_second();
    }
}
