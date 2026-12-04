#!/usr/bin/env bash
# Starts Node.js with its inspector, ticking once per second.
#
#   ./run-node.sh                inspector on 127.0.0.1:9229
#   ./run-node.sh 9230           another port
#   ./run-node.sh 0              OS-chosen port (Hexana finds it among the process's sockets)
#   ./run-node.sh 9229 brk       --inspect-brk: wait for the debugger before running
set -euo pipefail
cd "$(dirname "$0")"
source ./common.sh
NODE="${NODE:-node}"
PORT="${1:-9229}"
FLAG="--inspect"
[[ "${2:-}" == "brk" ]] && FLAG="--inspect-brk"

exec "$NODE" "$FLAG=127.0.0.1:$PORT" node/run.mjs
