#!/usr/bin/env bash
# Starts WAMR's iwasm with its debug server. Needs an iwasm built with
# -DWAMR_BUILD_DEBUG_INTERP=1 (Homebrew's is not; set IWASM to your build).
#
#   ./run-iwasm.sh               debug server on 127.0.0.1:1234
#   ./run-iwasm.sh 4321          another port
#   ./run-iwasm.sh --spaces      run a copy of the module from a directory with spaces
set -euo pipefail
cd "$(dirname "$0")"
source ./common.sh
IWASM="${IWASM:-iwasm}"

# iwasm prints its help and exits non-zero without a module; ignore the status.
HELP="$("$IWASM" 2>&1 || true)"
if [[ "$HELP" != *"-g="* ]]; then
    echo "$IWASM has no -g= option: build WAMR with -DWAMR_BUILD_DEBUG_INTERP=1 and set IWASM" >&2
    exit 1
fi

MODULE="$PWD/wasm/app.wasm"
if [[ "${1:-}" == "--spaces" ]]; then
    shift
    DIR="$(temp_dir)/hexana wasm attach"
    mkdir -p "$DIR"
    cp wasm/app.wasm "$DIR/app.wasm"
    MODULE="$DIR/app.wasm"
fi
PORT="${1:-1234}"
MODULE="$(native_path "$MODULE")"

echo "$(pid_hint)iwasm debug server on 127.0.0.1:$PORT, module $MODULE"
exec "$IWASM" "-g=127.0.0.1:$PORT" "$MODULE"
