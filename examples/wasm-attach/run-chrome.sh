#!/usr/bin/env bash
# Serves this folder on http://127.0.0.1:8765 and opens Chrome with remote
# debugging and two tabs: the wasm demo and a decoy tab without wasm (so the
# debugger asks which tab to attach to). Uses a throwaway profile; Chrome
# refuses --remote-debugging-port on your default profile. Ctrl+C stops both.
#
#   ./run-chrome.sh              DevTools on port 9222
#   ./run-chrome.sh 0            OS-chosen port (written to <profile>/DevToolsActivePort)
#
# On Windows, run it from Git Bash. It finds Chrome or Edge in their usual
# install folders.
set -euo pipefail
cd "$(dirname "$0")"
source ./common.sh
PORT="${1:-9222}"
HTTP_PORT="${HTTP_PORT:-8765}"
PROFILE="$(native_path "$(temp_dir)/hexana-wasm-attach-chrome")"

find_chrome() {
    if [[ -n "${CHROME:-}" ]]; then echo "$CHROME"; return; fi
    local c
    local candidates=(
        "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
        "/Applications/Chromium.app/Contents/MacOS/Chromium"
        google-chrome google-chrome-stable chromium chromium-browser
    )
    if [[ $IS_WINDOWS == 1 ]]; then
        local base
        for base in "${PROGRAMFILES:-}" "${ProgramW6432:-}" "${LOCALAPPDATA:-}"; do
            [[ -n "$base" ]] || continue
            base="$(cygpath -u "$base" 2>/dev/null || echo "$base")"
            candidates+=("$base/Google/Chrome/Application/chrome.exe" "$base/Microsoft/Edge/Application/msedge.exe")
        done
        # PROGRAMFILES(X86) can't be read as a bash variable.
        candidates+=("/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe" chrome.exe msedge.exe)
    fi
    for c in "${candidates[@]}"; do
        if [[ -x "$c" ]] || command -v "$c" >/dev/null 2>&1; then echo "$c"; return; fi
    done
    echo "Chrome not found: set CHROME" >&2
    exit 1
}
CHROME_BIN="$(find_chrome)"

# On Windows, `python3` may be the Microsoft Store stub; try the py launcher too.
find_python() {
    local p
    for p in python3 python "py -3"; do
        if $p -c "import http.server" >/dev/null 2>&1; then echo "$p"; return; fi
    done
    echo "Python 3 not found: it serves the pages" >&2
    exit 1
}
PYTHON="$(find_python)"

# The server log (stderr) is shown only if it fails to start, e.g. port in use.
SERVER_LOG="$(mktemp)"
$PYTHON -m http.server "$HTTP_PORT" --bind 127.0.0.1 >/dev/null 2>"$SERVER_LOG" &
SERVER=$!
trap 'kill $SERVER 2>/dev/null && { wait $SERVER 2>/dev/null || true; }; rm -f "$SERVER_LOG"' EXIT

for _ in $(seq 1 50); do
    if ! kill -0 "$SERVER" 2>/dev/null; then
        tail -n 3 "$SERVER_LOG" >&2
        echo "web server failed to start on 127.0.0.1:$HTTP_PORT (port in use? set HTTP_PORT)" >&2
        exit 1
    fi
    if curl -fsS -o /dev/null "http://127.0.0.1:$HTTP_PORT/web/index.html" 2>/dev/null; then break; fi
    sleep 0.1
done
if ! curl -fsS -o /dev/null "http://127.0.0.1:$HTTP_PORT/web/index.html" 2>/dev/null; then
    echo "web server on 127.0.0.1:$HTTP_PORT is not serving web/index.html (another service on that port? set HTTP_PORT)" >&2
    exit 1
fi

echo "Chrome DevTools port $PORT, profile $PROFILE, pages served from http://127.0.0.1:$HTTP_PORT/web/"
"$CHROME_BIN" --remote-debugging-port="$PORT" --user-data-dir="$PROFILE" \
    --no-first-run --no-default-browser-check \
    "http://127.0.0.1:$HTTP_PORT/web/index.html" "http://127.0.0.1:$HTTP_PORT/web/decoy.html"
