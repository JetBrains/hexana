#!/usr/bin/env bash
# Builds the wasm32 fixtures in test-data/wasm32 and their llvm-dwarfdump texts. See README.md.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
src="$here/src"
out="$here/test-data/wasm32"
sdk="${WASI_SDK:-$HOME/wasi-sdk}"
clang="$sdk/bin/clang"
linker="$sdk/bin/wasm-ld"
dwarfdump="${LLVM_DWARFDUMP:-$sdk/bin/llvm-dwarfdump}"
rustc="${RUSTC:-rustc}"

for tool in "$clang" "$linker" "$dwarfdump" "$rustc" python3; do
  if ! command -v "$tool" >/dev/null; then
    echo "Required command not found: $tool (set WASI_SDK, LLVM_DWARFDUMP or RUSTC)" >&2
    exit 1
  fi
done

clang_version=$("$clang" --version | sed -n '1p')
case "$clang_version" in
  *"version 20.1.8"*) ;;
  *)
    if [ "${ALLOW_OTHER_CLANG:-}" != 1 ]; then
      echo "Expected clang 20.1.8 (wasi-sdk 27.0), found: $clang_version. Set ALLOW_OTHER_CLANG=1 to use it anyway." >&2
      exit 1
    fi
    ;;
esac

echo "clang: $clang_version"
echo "wasm-ld: $("$linker" --version)"
echo "llvm-dwarfdump: $("$dwarfdump" --version | grep -i 'version')"
echo "rustc: $("$rustc" --version)"

objects=$(mktemp -d)
trap 'rm -rf "$objects"' EXIT
mkdir -p "$out/broken"

# The names of the sources go into the debug info, so everything is compiled from the source folder with relative names.
cd "$src"

compile() { # object, source, options...
  local object="$objects/$1" source="$2"
  shift 2
  "$clang" --target=wasm32 -c -nostdlib -ffreestanding -fdebug-compilation-dir=. "-ffile-prefix-map=$src=." \
    "$@" "$source" -o "$object"
}

link() { # module, objects... ; wasm-ld is called directly, because the clang driver may run wasm-opt
  local module="$1"
  shift
  (cd "$objects" && "$linker" --entry=_start "$@" -o "$out/$module.wasm")
}

dump() { # module path without extension, relative to the output folder
  (
    cd "$out"
    {
      echo "# sha256 $(shasum -a 256 "$1.wasm" | cut -d ' ' -f 1)"
      "$dwarfdump" --all "$1.wasm" | sed 's/[[:space:]]*$//'
    } > "$1.dwarfdump.txt"
  )
}

compile c5O0.o wasm_debug.c -gdwarf-5 -O0
compile c5O2.o wasm_debug.c -gdwarf-5 -O2
compile c4O0.o wasm_debug.c -gdwarf-4 -O0
compile first.o wasm_debug.c -gdwarf-5 -O0 -DWITH_SECOND_UNIT
compile second.o wasm_second.c -gdwarf-5 -O0
compile header.o wasm_header.c -gdwarf-5 -O0
compile variadic.o wasm_variadic.cpp -gdwarf-4 -O0 -std=c++17

link c-dwarf5-O0 c5O0.o
link c-dwarf5-O2 c5O2.o
link c-dwarf4-O0 c4O0.o
link c-dwarf5-two-units first.o second.o
link c-dwarf5-header header.o
link cpp-dwarf4-variadic variadic.o

"$rustc" --target wasm32-unknown-unknown --edition 2021 --crate-type cdylib --crate-name wasm_debug \
  -C opt-level=0 -C dwarf-version=5 -C debuginfo=2 -C panic=abort --remap-path-prefix "$src=." \
  wasm_debug.rs -o "$out/rust-dwarf5.wasm"

for module in c-dwarf5-O0 c-dwarf5-O2 c-dwarf4-O0 c-dwarf5-two-units c-dwarf5-header cpp-dwarf4-variadic rust-dwarf5; do
  dump "$module"
done

python3 "$here/break-wasm-fixtures.py" "$out"
dump broken/removed-at-zero

echo "fixture output: $out"
