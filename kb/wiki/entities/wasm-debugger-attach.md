# Wasm debugger attach (Run | Attach to Process)

Hexana's Wasm debuggers can attach to a local process the IDE did not start, through the
platform's **Run | Attach to Process…** dialog (any IntelliJ-based IDE, including Rider/CLion).

## Where the code lives

- `plugins-shared/.../shared/WasmAttachTarget.kt`: pure command-line detection
  (`detectWasmAttachTarget(executableName, args)`), shared with VS Code and tested in commonTest
  `WasmAttachTargetTest`. IntelliJ-only plumbing is tested in `WasmAttachDebuggerProviderTest`.
- `idea-plugin/.../run/attach/WasmAttachDebuggerProvider.kt`: the
  `xdebugger.attachDebuggerProvider` (local host only). It builds the starter and starts the session
  with `startAttachedDebugSession` (`DebugSessionStartCompat.kt`: session builder on 261+,
  `startSessionAndShowTab` before that).

## Locking on the EDT (before 2026.2)

The attach dialog calls `attachDebugSession` from a plain Swing event, without the write-intent lock.
Before 2026.2, `ProgressRunner` rejects `runProcessWithProgressSynchronously` there with "Running sync
tasks on pure EDT (w/o IW lock) is dangerous for several reasons" (balloon "Error running 'pid N'");
the 262 branch dropped the check, so only older IDEs fail. The progress and the session start go through
`withWriteIntentOnEdt` (`DebugSessionStartCompat.kt`). It must call `WriteIntentReadAction.compute(Computable)`:
the `ThrowableComputable` overload is named `computeThrowable` in 262, so neither name links on all of
252–262. Found by the UI test on 2025.3.4, 2026-12-22; checked against the 252, 253 and 262 platform sources.

## Recognized targets

| Process | Endpoint read from | Debugger |
|---|---|---|
| `wasmtime … -g/--gdbstub <host:port>` | flag before the module | LLDB `process connect --plugin wasm` → `WasmtimeGdbDebugProcess` |
| `iwasm -g=<host:port>` | flag before the module | same → `WamrDebugProcess` |
| `node --inspect[-brk/-wait][=…]`, `--inspect-port` | node options before the script (default 9229) | `/json/list` → `CdpDebugProcess` |
| Chromium with `--remote-debugging-port=N` (not `--type=` helpers) | port, or `<user-data-dir>/DevToolsActivePort` when N is 0 | first `page` target from `/json` → `CdpDebugProcess` |

Endpoints on an OS-chosen port (`node --inspect=0`, `-g host:0`, `--remote-debugging-port=0`) are
returned with port 0 and `needsPortDiscovery`. See "OS-chosen ports" below. A gdbstub already held by
an open session is hidden, because a stub serves one client. Port-0 targets that are direct children of
the IDE are hidden too: they are Hexana's own launches (`--inspect-brk=0`, Hexana's Chrome), which
already have a session. Wildcard listen addresses map to `127.0.0.1`.

## Module / DWARF resolution

- The module path is the first `.wasm`/`.cwasm` argument, or a quoted `.wasm` path inside an inline
  `node -e` script (Hexana's Node runner). Relative paths are tried against `/proc/<pid>/cwd`
  (Linux only), then the project dir.
- LLDB sessions read DWARF from the stub regardless. The local file only adds the variable resolver
  and the Wasm disassembly tab.
- CDP sessions without a local module (`wasmFilePath == null`) build their resolvers from the first
  wasm script's `Debugger.getScriptSource` `bytecode` (`loadDebugInfoFromTargetIfNeeded`). This runs
  after `Debugger.enable`, which replays `scriptParsed` for modules that are already compiled, and
  before each breakpoint registration. Launched sessions keep using the file.

## Detach, not kill

- LLDB sessions: the runtime handler is `null`, so `detachOnStop` is true. The session handler and
  `stop()` send `process interrupt` (if running) + `process detach` + `quit` and destroy LLDB only after
  a 3 s grace period, so the detach packet reaches the stub. The launch flows are unchanged.
- CDP sessions use a `DetachedTargetProcessHandler` stand-in, and stopping only closes the WebSocket.

## OS-chosen ports

`plugins-shared/.../shared/ListeningPorts.kt` parses the process's listening TCP sockets:
- `lsof -nP -a -p PID -iTCP -sTCP:LISTEN -Fn` on macOS (`/usr/sbin/lsof`);
- `/proc/net/tcp*` joined with the socket inodes of `/proc/<pid>/fd` links on Linux, falling back to
  `lsof`;
- `netstat -ano` on Windows. A listening row is recognized by its `0.0.0.0:0` / `[::]:0` foreign
  address, because the state column is localized.

Hosts run these sources: `run/attach/ProcessListeningPorts.kt` in IntelliJ, `listeningEndpoints` in
VS Code. Then:
- **gdbstub:** not probed, since probing would take the single client slot. The runtime must listen on
  exactly one port, otherwise attach fails with the list of ports. wasmtime 44 itself prints
  "listening on 127.0.0.1:0", so discovery is the only way to find the real port.
- **Node:** probe `/json/list` on each port.
- **Chrome:** `DevToolsActivePort` first, then probe `/json` for a `page` on each port.

## Command lines

- **Exact argv where the OS has it:** `/proc/<pid>/cmdline` (Linux) is read instead of the space-joined
  listing (IntelliJ: `exactArguments`; VS Code: `detectProcess` → `detectAttachTargetFromArgs`).
- **Windows** lines keep their quotes but use backslash-literal rules: `splitWindowsCommandLine`
  (`CommandLineToArgvW` semantics). The older `splitOptions` treats `\` as an escape and mangles paths.
  - **IntelliJ ignores `ProcessInfo.args` on Windows.** The platform's `ProcessListUtil.extractCommandLineArgs`
    returns `""` unless the first command-line token ends with the image name, so `node --inspect app.js`
    typed in `cmd.exe` (and every npm script) had no arguments. `windowsArgumentsAfterExecutable(commandLine,
    imageName)` splits the full line and drops the executable: a bare `node`, a quoted path, or an unquoted
    path with spaces (several tokens, up to the first one naming the image). Verified 2026-12-04 by
    decompiling `ProcessListUtil` from IU-262.8665.258.
  - **VS Code** lists processes with `Get-CimInstance Win32_Process` through the system-directory
    `powershell.exe`, and sets `[Console]::OutputEncoding` to UTF-8 first. Otherwise piped output is in
    the OEM code page, and non-ASCII paths (user names) reach Node garbled.
- **macOS `ps`** joins argv without quoting:
  - VS Code takes the executable path from `ps -o comm` and cuts it off verbatim
    (`detectWasmAttachTargetFromCommandLine(executable = …)`). IntelliJ's `ProcessInfo` already
    separates it.
  - A module path that got split is rejoined into `wasmPathCandidates`, longest first. Rejoining stops
    at options, `key=value` words and `host:port` words. Hosts take the first candidate that exists.
  - Node's inline runner path is found even after its quotes are stripped: `readFileSync(<path>.wasm)`.

## Browser tab choice

`plugins-shared/.../shared/CdpPageTargets.kt` turns a DevTools `/json` body (strict kotlinx JSON; a malformed body yields no tabs)
into the tabs a chooser offers:
- only `type == "page"` targets with a `webSocketDebuggerUrl` (a tab already held by DevTools has none);
- browser-internal pages are dropped (`chrome://`, `devtools://`, `chrome-extension://`, `edge://`,
  `about:blank`, …) unless nothing else is open;
- the browser's order is kept, most recently active first.

`matchingPages` filters by URL or title substring.

How each host chooses:
- **IntelliJ:** `CdpDebugRunner.listDebuggablePages(port, host)`. With several tabs, `attachDebugSession`
  shows a `JBPopupFactory` chooser (title, then the URL greyed, speed search over both). The session is
  named `<process> (<pid>): <tab>`.
- **VS Code:** `chooseBrowserPage(host, port, pageUrl)` opens a QuickPick.
  - The optional `pageUrl` attach attribute narrows the list first, so one match connects without
    asking. A `pageUrl` that matches nothing errors and lists the open tab URLs.
  - Dismissing the QuickPick ends the attach quietly (`AttachCancelled`).
  - Port discovery (`discoverEndpoint`) only finds the DevTools endpoint now; the tab choice happens after.
- Both hosts keep a discovered endpoint's host (a browser may listen on `::1` only), and skip a
  listening port whose `/json` has no debuggable page.
- IntelliJ builds the `CdpSourceLocationResolver` during background preparation: the chooser callback
  runs on the EDT.

Verified with headless Chrome: of 7 targets (3 pages, the omnibox `browser_ui`, 3 extension service
workers), the two non-internal pages were offered in recency order, and `pageUrl` picked one directly.
Headless Chrome accepts a single start URL; open more tabs with `PUT /json/new?<url>`.

## Page navigation (CDP)

Verified with headless Chrome: a top-level navigation sends `Runtime.executionContextsCleared`, not
`executionContextDestroyed`. `executionContextDestroyed` fires for iframes and workers too, so it now
ends the session only for Node.js.

On `executionContextsCleared`, browser sessions:
- forget the page's scripts, the wasm `scriptId` and the `wasmScriptSeen` flag (VS Code also clears
  its offset dedup map);
- drop debug info read from the previous page's bytecode.

The next page's module goes through the usual instrumentation pause, which re-registers the breakpoints.

## Manual test project

`examples/wasm-attach/` (see its README) has:
- one freestanding `src/tick.c` with two marked breakpoint lines, used by every runtime;
- committed `-O0` DWARF modules (`wasm/app.wasm` WASI command, `wasm/lib.wasm` with no imports),
  built by `build.sh` with `-fdebug-prefix-map`;
- `run-wasmtime.sh`, `run-iwasm.sh`, `run-node.sh` and `run-chrome.sh`, with port, port-0 and
  `--spaces` variants (Chrome gets two tabs, the demo plus a decoy);
- `.vscode/launch.json` with the attach configurations.

Homebrew's iwasm 2.4.5 has no `-g`, so WAMR needs a `WAMR_BUILD_DEBUG_INTERP=1` build.

On Windows the scripts run in Git Bash. `common.sh` converts paths for native tools (`cygpath -m`)
and leaves out the pid, since Git Bash's `$$` is not the Windows pid. `run-chrome.sh` finds
Chrome or Edge and a working Python (`python3` can be the Microsoft Store stub).

## Bugs the test project surfaced (fixed 2026-12-01)

- **Streaming-compiled modules:** Chrome names them after their fetch URL (`http://…/lib.wasm`,
  `scriptLanguage: "WebAssembly"`), not `wasm://`. Node and Hexana's own browser runner compile from
  a buffer, which is why it went unnoticed.
  - Both CDP debuggers now key on `isWasmScript(url, scriptLanguage)`: `CdpClient.ScriptInfo.isWasm`
    in IntelliJ, `scripts[].isWasm` in VS Code.
  - Pre-load `urlRegex` breakpoints use `WASM_SCRIPT_URL_REGEX`, which also matches `.wasm` URLs.
- **VS Code `setBreakpoints` never removed a source's earlier CDP breakpoints,** so a breakpoint
  removed in the editor kept pausing. `removeSourceBreakpoints` runs first now, and
  `originalBreakpointMessages` keeps only the latest request per source.
- **VS Code repeat-hit heuristic:** after Continue, a hit of the same breakpoint set was auto-resumed,
  meant for wasm-bindgen helpers called once per argument. It never reset, so a breakpoint in
  recurring code stopped once per session. It now applies only within `REPEAT_HIT_WINDOW_MS`
  (100 ms) of the user's Continue. Auto-resumes don't move the window (fixed 2026-12-04): if they
  did, hits closer than 100 ms apart, such as a `requestAnimationFrame` loop, would never stop. IntelliJ
  never had it.

Verified end to end by driving the compiled VS Code adapters with DAP messages:
- Node: attach, stop with locals, stop again after Continue, detach while the process keeps running.
- Headless Chrome:
  - the tab chooser offered only the demo and decoy tabs;
  - the breakpoint stopped on page 1, and again after Continue;
  - after a navigation it stopped on page 2, where `i` restarts at 0;
  - after the breakpoint was removed there were no more stops.

## UI tests

The smallest portable scenario, in both IDEs: Node.js started by the test with
`--inspect=127.0.0.1:<free port>` (a fixed port, so no listening-port discovery), running a fixture
module once per second. Attach, see the session, end it, and check Node is still running.
- **IntelliJ:** `ui-driver-tests/.../HexanaWasmAttachDriverTest.kt` with `framework/HexanaAttachDsl.kt`.
  The test invokes `XDebugger.AttachToProcess`. In 2026.2 that opens a **dialog**: a process table
  (Executable, Process ID, User, Available Debuggers, Command Line), a focused search field, and a
  default **Attach with <debugger>** option button. Robot mouse clicks in this dialog fail on macOS
  (idea.log: "Click was unsuccessful … MOUSE_RELEASED event was missing"), on both the table and the
  button. So the helper types the pid into the search field, checks that the button names
  `Hexana WebAssembly`, and presses Enter. For IDEs before 2026.2 it falls back to the old list popup
  and its debugger submenu. The session is confirmed through the packaged probe's
  `wasmDebuggerTabState` (a `CdpDebugProcess`). Passed locally on macOS against IU-262.8665.258 on
  2026-12-04, in about 30 s plus IDE startup.
- **VS Code:** `vscode-plugin/test/src/ui-test/attach.test.ts`. The workspace (`test/fixtures`)
  has a committed `.vscode/launch.json` with only "Attach: pick a process". The test selects it in
  Run and Debug, starts it, and picks `(<pid>)` in the QuickPick. Attach sessions show
  **Disconnect**, not Stop: ExTester's `DebugToolbar.stop()` fails there, so the test uses
  `disconnect()`. Passed locally on macOS on 2026-12-04, in 13 s.

**Attach tests that need the Kotlin/JS bundle run against the installed VSIX.** TeamCity's "VSCode Unit
Tests" runs only npm steps and never builds `extension-lib.js`, so `extensionLib` is null there. Detection,
listening-port parsing and DevTools page filtering then find nothing: 7 attach tests failed in #1050,
2026-12-04. These tests use real sockets and processes (fake DevTools endpoints, the test process as an
OS-chosen-port target, an IPv6-only listener), so they now live in `vscode-plugin/test/src/vsix/wasmAttach.test.ts`.
`run-tests.ts` runs that suite with plain Mocha right after `install-vsix`, with
`HEXANA_INSTALLED_EXTENSION_DIR` naming the installed extension. The suite loads `out/WasmAttach.js` and
`extension-lib.js` from there, under the unit `vscode-mock`, so it tests the shipped plugin and needs no VS Code
window. It fails fast without that variable instead of skipping. `test/src/unit/wasmAttach.test.ts` keeps
the bundle-free cases. Run the suite locally:
`HEXANA_INSTALLED_EXTENSION_DIR=$PWD/.test-extensions/jetbrains.hexana-wasm-<version> node node_modules/mocha/bin/mocha.js 'out/vsix/**/*.test.js'`
in `vscode-plugin/test`, after `npm run compile`.

## Open points

- VS Code attach: see [[entities/vscode-wasm-debugger-attach-plan]].
- No end-to-end UI test, and no live LLDB connect/detach yet.
- **Single module per session:** both CDP debuggers assume one wasm module. `findWasmScriptId` takes
  the first wasm script, and pre-load `urlRegex` breakpoints match every module (`^wasm://` did
  before streaming support too). On a page with several modules, the same offsets can bind in
  unrelated modules, and their stops get resolved through the wrong DWARF. Fixing it needs module
  identity (URL or content hash) in both IntelliJ and VS Code.
- Stale CDP breakpoint ids from a previous page stay in the id maps. Removing such a breakpoint gets a
  CDP error, which is caught.
