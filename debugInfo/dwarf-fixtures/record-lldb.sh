#!/usr/bin/env bash
# Prints what LLDB makes of the intact and the broken modules. The README holds the recorded result.
# Usage: record-lldb.sh [module path in test-data/wasm32, without extension]...
set -euo pipefail

cd "$(dirname "$0")/test-data/wasm32"
lldb="${LLDB:-lldb}"
if [ $# -eq 0 ]; then
  set -- c-dwarf5-O0 broken/unsupported-form broken/one-unit-unsupported broken/line-table broken/one-line-table broken/scan-stopped
fi

"$lldb" --version
for module in "$@"; do
  echo "== $module"
  "$lldb" --batch --no-lldbinit \
    -o "target create $module.wasm" \
    -o "breakpoint set --file wasm_debug.c --line 20" \
    -o "image lookup --verbose --name add" 2>&1 </dev/null || true
done
