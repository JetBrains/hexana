#!/usr/bin/env bash
# Serves this folder on http://127.0.0.1:8765 and opens Chrome with remote
# debugging and two tabs: the wasm demo and a decoy tab without wasm (so the
# debugger asks which tab to attach to). Uses a throwaway profile; Chrome
# refuses --remote-debugging-port on your default profile. Ctrl+C stops both.
#
#   ./run-chrome.sh              DevTools on port 9222
#   ./run-chrome.sh 0            OS-chosen port (written to <profile>/DevToolsActivePort)
set -euo pipefail
cd "$(dirname "$0")"
PORT="${1:-9222}"
HTTP_PORT="${HTTP_PORT:-8765}"
TMP="${TMPDIR:-/tmp}"
PROFILE="${TMP%/}/hexana-wasm-attach-chrome"

find_chrome() {
    if [[ -n "${CHROME:-}" ]]; then echo "$CHROME"; return; fi
    local c
    for c in "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
             "/Applications/Chromium.app/Contents/MacOS/Chromium" \
             google-chrome google-chrome-stable chromium chromium-browser; do
        if [[ -x "$c" ]] || command -v "$c" >/dev/null 2>&1; then echo "$c"; return; fi
    done
    echo "Chrome not found: set CHROME" >&2
    exit 1
}
CHROME_BIN="$(find_chrome)"

python3 -m http.server "$HTTP_PORT" --bind 127.0.0.1 >/dev/null 2>&1 &
SERVER=$!
trap 'kill $SERVER 2>/dev/null || true' EXIT

echo "Chrome DevTools port $PORT, profile $PROFILE, pages served from http://127.0.0.1:$HTTP_PORT/web/"
"$CHROME_BIN" --remote-debugging-port="$PORT" --user-data-dir="$PROFILE" \
    --no-first-run --no-default-browser-check \
    "http://127.0.0.1:$HTTP_PORT/web/index.html" "http://127.0.0.1:$HTTP_PORT/web/decoy.html"
