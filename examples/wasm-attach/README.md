# Wasm debugger attach: manual test project

A small project for trying Hexana's **attach to a running Wasm app** in IntelliJ-based IDEs
(**Run | Attach to Process…**) and VS Code (`"request": "attach"`). The same C function runs under
all four supported runtimes, so one breakpoint works everywhere.

| Runtime | Start it with | Endpoint | Debugger |
|---|---|---|---|
| wasmtime 44+ | `./run-wasmtime.sh` | gdbstub `127.0.0.1:1234` | LLDB (wasm plugin) |
| WAMR (debug build) | `./run-iwasm.sh` | debug server `127.0.0.1:1234` | LLDB (wasm plugin) |
| Node.js | `./run-node.sh` | inspector `127.0.0.1:9229` | Hexana CDP |
| Chrome | `./run-chrome.sh` | DevTools port `9222`, two tabs | Hexana CDP |

## Layout

- `src/tick.c`: the code you debug. `tick(i)` runs once per second and calls `collatz_steps`. It's
  freestanding (no libc, no imports), so Node and Chrome need no glue.
  - **Breakpoint A** (line 24, `int steps = collatz_steps(start);`) is hit once per tick. Check the
    locals `i` and `start = 27 + i`.
  - **Breakpoint B** (line 13, `n = 3 * n + 1;`) is hit many times per tick.
- `src/main.c`: the WASI `main` for wasmtime and WAMR: a tick per second, printed to the terminal.
- `wasm/app.wasm` (WASI command) and `wasm/lib.wasm` (no imports): committed, `-O0`, with DWARF.
  `./build.sh` rebuilds both with wasi-sdk.
- `node/run.mjs`, `web/`: the Node and browser runners. `web/index.html` and `web/page2.html` both run
  the module; `web/decoy.html` has no wasm.
- `.vscode/launch.json`: ready-made VS Code attach configurations.

## Prerequisites

- A Hexana build with attach support: run the sandbox IDE with `./gradlew :idea-plugin:runIde`, or
  the VS Code extension with `vscode-plugin/build-and-run-locally.sh`.
- **wasmtime 44+** for the wasmtime scenario (`wasmtime run --help` lists `-g, --gdbstub`).
- **LLDB with the wasm process plugin** for wasmtime and WAMR. The managed wasi-sdk LLDB from Hexana's
  WebAssembly settings page works. VS Code needs `lldb-dap` (`hexana.lldbDapPath`).
- **iwasm built with `-DWAMR_BUILD_DEBUG_INTERP=1`** for the WAMR scenario. Homebrew's iwasm
  (2.4.5) isn't, and `run-iwasm.sh` says so. Point `IWASM=` at your build.
- **Node.js** and **Chrome or Chromium** (`CHROME=` overrides the path), plus `python3` for the
  local web server.
- **wasi-sdk** only to rebuild the modules. `build.sh` finds `$WASI_SDK`, Hexana's managed copy,
  `/opt/wasi-sdk` or `~/wasi-sdk`.

### Windows

Run the scripts from **Git Bash** (MSYS2 and Cygwin work too). They pass Windows paths
(`C:/…`) to the native tools, and `run-chrome.sh` finds Chrome or Edge in their install
folders and Python through `python3`, `python` or `py -3`. Git Bash's `$$` isn't the Windows
process id, so the scripts don't print a pid: look for `wasmtime.exe`, `iwasm.exe`, `node.exe`
or `chrome.exe` / `msedge.exe` in the attach list. `run-node.sh` still prints Node's own pid.

The attach list finds processes started from any shell, including `cmd.exe` and npm scripts,
which leave the executable as typed (`node --inspect …`).

## Open the project

Open **this folder** (`examples/wasm-attach`) as the project, not the whole repository, so the
`src/tick.c` breakpoint resolves against the module's DWARF (`src/tick.c`) and VS Code picks up
`.vscode/launch.json`. In the following sections, "attach" means:

- **IntelliJ / Rider / CLion:** **Run | Attach to Process…** (Ctrl+Alt+F5 / ⌥⌘F5), then pick the
  process. Its entry reads *Hexana WebAssembly (…)*.
- **VS Code:** Run and Debug, then choose a configuration and press F5. **Attach: pick a process**
  opens a list of every attachable process.

Set **Breakpoint A** first. Breakpoints set after attaching work too, but with wasmtime only from the next stop on.

## Scenarios

### 1. wasmtime gdbstub

1. `./run-wasmtime.sh`. wasmtime prints "Debugger listening on 127.0.0.1:1234" and **waits**; nothing
   ticks yet.
2. Attach. In IntelliJ: *Hexana WebAssembly (Wasmtime gdbstub 127.0.0.1:1234)*. In VS Code:
   **Attach: pick a process** or **Attach: wasmtime gdbstub :1234**.
3. Expect a stop at breakpoint A with `i = 0, start = 27`. Continue: the next tick stops with
   `i = 1`.
4. Stop the debug session. Expect wasmtime to **keep running** and printing ticks (detach, not kill).
5. The process is no longer offered while a session holds its stub. After you stop the session it is
   offered again, but wasmtime 44 accepts one debugger connection, so a second attach may be refused.

### 2. WAMR debug server

Same as 1 with `./run-iwasm.sh` and *WAMR gdbstub*, or **Attach: WAMR gdbstub :1234** in VS Code.

### 3. Node.js inspector

1. `./run-node.sh`. Ticks start right away and print to the terminal.
2. Attach: *Hexana WebAssembly (Node.js inspector 127.0.0.1:9229)*, or **Attach: Node.js :9229**.
3. Expect a stop at breakpoint A within a second. No `wasmFile` is configured: the debugger reads the
   module and its DWARF from the running process. Continue: it stops again on the next tick.
4. Stop the session. Node keeps ticking.
5. Variant: `./run-node.sh 9229 brk` (`--inspect-brk`) waits for the debugger before the first tick.

### 4. Chrome, tab chooser and navigation

1. `./run-chrome.sh`. Chrome opens with a throwaway profile and two tabs: **Wasm attach demo** and
   **Decoy tab (no wasm)**. Ctrl+C in the terminal closes the web server.
2. Attach to the Chrome browser process. Expect a chooser listing **Wasm attach demo** and **Decoy tab**:
   an IntelliJ popup, or a VS Code QuickPick via **Attach: Chrome :9222 (asks for the tab)**.
   `chrome://` pages, extensions and service workers are never listed. Pick *Wasm attach demo*.
3. Expect a stop at breakpoint A. The page loads the module with `WebAssembly.instantiateStreaming`,
   so Chrome names the script after its URL (`…/wasm/lib.wasm`), not `wasm://`.
4. In VS Code, **Attach: Chrome :9222, demo tab via pageUrl** connects to the demo tab without asking.
5. **Navigation:** continue, then click *Navigate to page 2* in the page. Expect the session to stay
   alive and breakpoint A to stop again on page 2, where `i` restarts at 0.
6. Stop the session. The page keeps ticking.

### 5. OS-chosen ports

The process lets the OS pick the port, and Hexana finds it among the process's listening sockets.

- `./run-wasmtime.sh 0`: wasmtime itself prints `127.0.0.1:0`. The attach entry reads *port chosen at
  startup*, and attaching connects to the real port.
- `./run-node.sh 0`: the same for the Node inspector.
- `./run-chrome.sh 0`: Chrome writes the port to `<profile>/DevToolsActivePort`. Use **Attach: pick a
  process** in VS Code; the fixed-port Chrome configurations expect 9222.

### 6. A module path with spaces

`./run-wasmtime.sh --spaces` (or `./run-iwasm.sh --spaces`) runs a copy of the module from
`$TMPDIR/hexana wasm attach/app.wasm`. macOS `ps` loses the quoting. Attach with **pick a process**
(VS Code) or **Attach to Process** (IntelliJ), and check that the Wasm disassembly tab shows the
module, meaning the spaced path was resolved.

### 7. Breakpoint removal (VS Code)

While attached to Node or Chrome, remove breakpoint A. Expect no more stops. Add it back and stops
resume.

## Checklist

- [ ] The process list shows only processes with a debug endpoint, labelled with runtime and endpoint
      (or *port chosen at startup*).
- [ ] Breakpoint A stops with the right `i` / `start`, and again after Continue.
- [ ] Stepping over (F8 / F10) moves line by line in `tick.c`. Stepping into `collatz_steps` works.
- [ ] Stopping the session leaves the process running (ticks continue in its terminal or page).
- [ ] The Chrome tab chooser lists exactly the two tabs; `pageUrl` skips it.
- [ ] A Chrome navigation keeps the session, and the breakpoint still works on page 2.
- [ ] Port 0 and `--spaces` variants attach.

## Troubleshooting

- **No stop under wasmtime/WAMR:** the LLDB in use lacks the wasm process plugin. Use the managed
  wasi-sdk LLDB from the WebAssembly settings page, or `hexana.lldbDapPath` in VS Code.
- **wasmtime process missing from the list:** check `wasmtime run --help` mentions `--gdbstub`
  (wasmtime 44+).
- **Port already in use:** pass another port (`./run-wasmtime.sh 4321`, `./run-node.sh 9230`,
  `./run-chrome.sh 9333`). Update the port in the fixed-port VS Code configurations, or use
  **pick a process**.
- **Chrome reuses an existing window:** quit the Chrome started by `run-chrome.sh` (its profile is
  `$TMPDIR/hexana-wasm-attach-chrome`) and run the script again.
- **Rebuilding:** `./build.sh`. It uses `-fdebug-prefix-map` so the DWARF names `src/tick.c`, not a
  checkout path.
