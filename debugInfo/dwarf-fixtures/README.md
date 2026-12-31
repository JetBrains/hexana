# DWARF Fixtures

This directory contains reproducible source inputs and checked-in DWARF parser fixtures.

Fixture binaries live in `debugInfo/dwarf-fixtures/test-data/` and are committed so parser tests can run without Docker or native toolchains. Use the generator only when intentionally refreshing the fixture set.

## Docker Build

Run from the repository root:

```bash
docker build -t hexana-dwarf-fixtures:build debugInfo/dwarf-fixtures
mkdir -p debugInfo/dwarf-fixtures/test-data
docker run --rm \
  -v "$PWD/debugInfo/dwarf-fixtures":/src:ro \
  -v "$PWD/debugInfo/dwarf-fixtures/test-data":/out \
  hexana-dwarf-fixtures:build
```

Expected outputs include:

- `test-data/elf/line-table-64.o`
- `test-data/elf/line-table-64.elf`
- `test-data/elf/line-table-64.elf.debug_line.bin`
- `test-data/elf/line-table-64.elf.dwarfdump.txt`
- `test-data/manifest.txt`

The executable `.debug_line` section is dumped separately so `debugInfo:dwarf` tests can exercise line-table parsing without depending on ELF parsing. The executable fixture is linked, not just compiled, so `DW_LNE_set_address` contains a real 64-bit address payload rather than object-file relocation placeholders.

## Fixtures Built Without Docker

`test-data/wasm32/operand-stack.wasm` is built from `test-data/wasm32/operand-stack.wat` with `wasm-tools` 1.245.1; the Docker build does not produce it. Its DWARF 5 line table keeps file and directory names in `.debug_str`. The source path is stored in the file, so run the command from a folder that holds `src/operand-stack.wat`:

```bash
wasm-tools parse --generate-dwarf lines src/operand-stack.wat -o operand-stack.wasm
```

`repro-loop.wasm` and `many-functions.wasm` are built the same way from the `.wat` files next to them:

```bash
wasm-tools parse --generate-dwarf lines src/repro-loop.wat -o repro-loop.wasm
wasm-tools parse --generate-dwarf lines src/many-functions.wat -o many-functions.wasm
```

`repro-loop` has one instruction per line and a loop that calls `$tick`. `many-functions` has 130 functions, so the function count of its code section takes two bytes.

## Wasm Modules of clang and rustc

The other modules in `test-data/wasm32` come from the C, C++ and Rust sources in `src/` that start with `wasm_`:

```bash
bash debugInfo/dwarf-fixtures/build-wasm-fixtures.sh
```

The script needs wasi-sdk 27.0 (`WASI_SDK`, default `$HOME/wasi-sdk`), `rustc` with the target `wasm32-unknown-unknown`, and Python 3. `LLVM_DWARFDUMP` and `RUSTC` select other tools. It stops if clang is not 20.1.8; `ALLOW_OTHER_CLANG=1` switches this check off. The modules are never changed by `wasm-opt`: `wasm-ld` is called directly, and `rustc` calls its own linker.

The committed files were built with:

| Tool | Version |
|---|---|
| clang | 20.1.8-wasi-sdk (llvm-project 87f0227cb601) |
| wasm-ld | LLD 20.1.8 |
| llvm-dwarfdump | 20.1.8-wasi-sdk |
| rustc | 1.93.1 (01f6ddf75) |

Next to each module is the text of `llvm-dwarfdump --all`. Its first line is the hash of the module it was made from.

- `expected.tsv` holds the facts of the dumps that tests compare with Hexana's readers. It is written by hand from the dumps, never from Hexana's output. `DwarfFixtureFilesTest` counts it again. After a new build, change it until that test passes.
- `run-values.tsv` holds the values of variables at run time. `FixtureRunValuesTest` compares them with a run in Node.js.
- `broken/` holds modules with damaged debug info. `break-wasm-fixtures.py` makes them from the intact modules by replacing single bytes, and says which.

`removed_by_linker` in `wasm_debug.c` is called by nobody. The linker drops its code, its debug info stays. This `wasm-ld` writes the start address 0xFFFFFFFF for it, older versions wrote 0. `llvm-dwarfdump` prints `dead code` for the first and leaves out the line rows. `broken/removed-at-zero.wasm` has the 0. Its variables `ghost_input`, `ghost_step` and `ghost_sum` must never appear in a debug session.

`clamp` in `c-dwarf5-header.wasm` is compiled from the header `wasm_header.h`. That is file 1 of the line table, and the rows of `clamp` do not set the file: DWARF 5 starts every sequence with file 1. The rows of `rust-dwarf5.wasm` do not set it either.

### Stops for Manual Checks

Open the folder `debugInfo/dwarf-fixtures` as the project. IntelliJ allows a breakpoint only in a source that a Wasm module of the project names, so `test-data/wasm32/c-dwarf5-two-units.wasm` must be in the opened folder, also for the checks with the broken modules.

The offset is the one where the breakpoint is requested, relative to the code section. `run-values.tsv` holds the same offset. V8 stops exactly there, which `FixtureRunValuesTest` checks. The values are those of the first stop at the line. "Not read": the location is in a list that Hexana does not read. "Unset": the variable has no defined value yet.

| Module | Function | Source | Line | Offset | Variables |
|---|---|---|---|---|---|
| `c-dwarf5-O0` | `add` | `wasm_debug.c` | 21 | `0x42` | `left` = 2, `right` = 5, `sum` = 7 |
| `c-dwarf5-O0` | `mix` | `wasm_debug.c` | 28 | `0xc8` | `seed` = 7, `count` = 4, `total` = 1, `step` = 0 |
| `c-dwarf5-O0` | `classify` | `wasm_debug.c` | 37 | `0x1f4` | `level` = -5, `amount` = 368, `scaled` = 1465, `result` = 7 |
| `c-dwarf5-O0` | `_start` | `wasm_debug.c` | 54 | `0x2cc` | `added` = 7, `mixed` = 368, `classified` = 7 |
| `c-dwarf5-O2` | `add` | `wasm_debug.c` | 20 | `0x5` | `left` = 2, `right` = 5, `sum` not read |
| `c-dwarf5-O2` | `mix` | `wasm_debug.c` | 28 | `0x54` | `seed` = 7, `count` not read, `total` not read, `step` not read |
| `c-dwarf5-O2` | `classify` | `wasm_debug.c` | 37 | `0xea` | `level` not read, `amount` = 368, `scaled` not read, `result` not read |
| `c-dwarf5-O2` | `_start` | `wasm_debug.c` | 49 | `0x127` | `added` not read, `mixed` not read, `classified` not read |
| `c-dwarf5-two-units` | `add` | `wasm_debug.c` | 21 | `0x42` | `left` = 2, `right` = 5, `sum` = 7 |
| `c-dwarf5-two-units` | `_start` | `wasm_debug.c` | 51 | `0x2cc` | `added` = 7, `mixed` = 368, `classified` = 7 |
| `c-dwarf5-two-units` | `add_twice` | `wasm_second.c` | 6 | `0x396` | `first` = 6, `bonus` = 1, `twice` unset |
| `c-dwarf5-two-units` | `add_twice` | `wasm_second.c` | 11 | `0x3ba` | `first` = 6, `bonus` = 1, `twice` = 1477 |
| `c-dwarf5-two-units` | `add_thrice` | `wasm_second.c` | 6 | `0x436` | `second` = 8, `extra` = 2, `thrice` unset |
| `c-dwarf5-two-units` | `add_thrice` | `wasm_second.c` | 17 | `0x468` | `second` = 8, `extra` = 2, `thrice` = 1501 |
| `c-dwarf5-header` | `clamp` | `wasm_header.h` | 4 | `0x99` | `value` = 9, `limit` = 4, `result` = 9 |
| `c-dwarf5-header` | `_start` | `wasm_header.c` | 8 | `0x3b` | `clamped` = 4 |

`broken/removed-at-zero` has the results of `c-dwarf5-O0`. The modules made from `c-dwarf5-two-units` use its lines. In `wasm_second.c`, line 6 belongs to `widen`, which is compiled into both functions. Line 51 of `wasm_debug.c` calls `add_twice`.

A variable that LLDB cannot give a value for is shown as "not read" where the table says so. No variable of these modules lacks `DW_AT_location`.

How the values follow from the literals in `_start`:

- `add(2, 5)`: `sum` = 2 + 5 = 7, and `ticks` becomes 7.
- `mix(7, 4)`: `total` starts at 1 and takes `total * 3 + 7` four times: 10, 37, 118, 361. `ticks` becomes 361, the result is 361 + 7 = 368.
- `classify(-5, 368)`: `factor` = 368 * 3 = 1104, `scaled` = 1104 + 361 = 1465. It is more than `limit` = 40, so `result` = `LEVEL_HIGH` = 7. `ticks` becomes 1465. `result` is not `level`, so the function returns 7.
- `add_twice(6, 1)`: `twice` = 6 * 2 + 1465 = 1477, and `ticks` becomes 1477.
- `add_thrice(8, 2)`: `thrice` = 8 * 2 + 1477 + 8 = 1501.
- `clamp(9, 4)`: `result` starts as `value` = 9, which is more than `limit` = 4, so the function returns 4.

### What LLDB Does With the Broken Modules

Recorded with `bash debugInfo/dwarf-fixtures/record-lldb.sh` and two versions, which give the same results: LLDB 21.0.0 (swiftlang, rev 82cdc19fa54d, Swift 6.3.3) and LLDB 22.1.0 of wasi-sdk 33.0 (rev 4434dabb6991). No program is run. The breakpoint is on line 20 of `wasm_debug.c`, the first statement of `add`. `LLDB` selects another LLDB, arguments select other modules.

| Module | Breakpoint in `add` | Variables of `add` |
|---|---|---|
| `c-dwarf5-O0` | resolves, `add + 36` at line 20 | `left`, `right`, `sum` |
| `broken/unsupported-form` | pending, no location | none, only the symbol `add` |
| `broken/one-unit-unsupported` | pending, no location | none, only the symbol `add` |
| `broken/line-table` | pending, no location | `left`, `right`, `sum`, without a line |
| `broken/one-line-table` | resolves, `add + 36` at line 20 | `left`, `right`, `sum` |
| `broken/scan-stopped` | resolves, `add + 36` at line 20 | `left`, `right`, `sum` |

For the two modules with an unsupported form LLDB warns: `unsupported DW_FORM value: 0x7e`. With `one-unit-unsupported` it loses the readable unit as well, so this module cannot be used for a check that needs a stop in LLDB. Use `one-line-table` for those checks.

Hexana reads the line table itself, and both modules have an intact one. In IntelliJ IDEA their pending source breakpoints are therefore set by address when a session runs through the debug server of Wasmtime or WAMR.

### A Runtime That Never Starts Its Debug Server

For checks of a start that fails or is cancelled, set this script as the path of Wasmtime or WAMR:

```bash
#!/bin/sh
case "$*" in
  --help | "run --help") echo "  -g, --debug-info  -D, --debug  gdbstub  -g=<ip>:<port>"; exit 0 ;;
esac
exec sleep 600
```

After the failure or the click on Cancel, `sleep 600` must not run any more.

## Local Build

The same script can be run locally when `clang`, `llvm-objcopy`, and `llvm-dwarfdump` are available:

```bash
debugInfo/dwarf-fixtures/build-dwarf-fixtures.sh
```

Set `SRC_DIR` and `OUT_DIR` to override source and output directories.
