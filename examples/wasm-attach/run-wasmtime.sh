#!/usr/bin/env bash
# Starts wasmtime with its gdbstub. wasmtime waits for a debugger before it
# runs the module, then prints a tick per second.
#
#   ./run-wasmtime.sh            gdbstub on 127.0.0.1:1234
#   ./run-wasmtime.sh 4321       another port
#   ./run-wasmtime.sh 0          OS-chosen port (wasmtime prints ":0"; Hexana finds the real one)
#   ./run-wasmtime.sh --spaces   run a copy of the module from a directory with spaces
set -euo pipefail
cd "$(dirname "$0")"
WASMTIME="${WASMTIME:-wasmtime}"

MODULE="$PWD/wasm/app.wasm"
if [[ "${1:-}" == "--spaces" ]]; then
    shift
    TMP="${TMPDIR:-/tmp}"
    DIR="${TMP%/}/hexana wasm attach"
    mkdir -p "$DIR"
    cp wasm/app.wasm "$DIR/app.wasm"
    MODULE="$DIR/app.wasm"
fi
PORT="${1:-1234}"

echo "pid $$: wasmtime gdbstub on 127.0.0.1:$PORT, module $MODULE"
exec "$WASMTIME" run -g "127.0.0.1:$PORT" -O opt-level=0 "$MODULE"
