#!/usr/bin/env bash
# Rebuilds wasm/app.wasm (WASI command, for wasmtime/WAMR) and wasm/lib.wasm
# (freestanding, no imports, for Node.js and Chrome), both -O0 with DWARF.
#
# Finds wasi-sdk in $WASI_SDK, then the copy Hexana's WebAssembly settings
# page downloads, then /opt/wasi-sdk and ~/wasi-sdk. On Windows, run it from
# Git Bash.
set -euo pipefail
cd "$(dirname "$0")"
source ./common.sh

find_wasi_sdk() {
    if [[ -n "${WASI_SDK:-}" ]]; then echo "$WASI_SDK"; return; fi
    local candidates=(
        "$HOME/Library/Application Support/JetBrains/Hexana/wasi-sdk"/wasi-sdk-*
        "${XDG_DATA_HOME:-$HOME/.local/share}/JetBrains/Hexana/wasi-sdk"/wasi-sdk-*
    )
    if [[ $IS_WINDOWS == 1 && -n "${APPDATA:-}" ]]; then
        candidates+=("$(cygpath -u "$APPDATA" 2>/dev/null || echo "$APPDATA")/JetBrains/Hexana/wasi-sdk"/wasi-sdk-*)
    fi
    candidates+=(
        /opt/wasi-sdk
        "$HOME/wasi-sdk"
    )
    local dir
    for dir in "${candidates[@]}"; do
        if [[ -x "$dir/bin/clang" || -x "$dir/bin/clang.exe" ]]; then echo "$dir"; return; fi
    done
    echo "wasi-sdk not found: set WASI_SDK, or install it from Hexana's WebAssembly settings page" >&2
    exit 1
}

SDK="$(find_wasi_sdk)"
CC="$SDK/bin/clang"
SYSROOT="$(native_path "$SDK/share/wasi-sysroot")"
# Relative DWARF paths (src/tick.c) instead of this machine's checkout path.
# Windows clang records C:\x\y, so the Windows forms of the path are mapped too.
# The sysroot headers are mapped too, so the SDK's install path stays out as well.
FLAGS=(-g -O0 "-fdebug-prefix-map=$PWD=." "-fdebug-prefix-map=$SDK=wasi-sdk")
if [[ $IS_WINDOWS == 1 ]]; then
    FLAGS+=("-fdebug-prefix-map=$(cygpath -m "$PWD")=." "-fdebug-prefix-map=$(cygpath -w "$PWD")=.")
    FLAGS+=("-fdebug-prefix-map=$(cygpath -m "$SDK")=wasi-sdk" "-fdebug-prefix-map=$(cygpath -w "$SDK")=wasi-sdk")
fi
mkdir -p wasm

"$CC" --target=wasm32-wasip1 --sysroot="$SYSROOT" "${FLAGS[@]}" \
    src/main.c src/tick.c -o wasm/app.wasm
"$CC" --target=wasm32 -nostdlib "${FLAGS[@]}" -Wl,--no-entry \
    src/tick.c -o wasm/lib.wasm

echo "built with $("$CC" --version | head -1)"
ls -l wasm/*.wasm
