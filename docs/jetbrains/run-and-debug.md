---
title: Running and Debugging WebAssembly Modules with Hexana (0.11)
description: How to run .wasm files from the IDE using Wasmtime, WAMR, GraalWasm, wazero, Node.js, or the browser, and how to use Hexana's experimental WASM debuggers.
version: "0.13"
---

# Running and Debugging WebAssembly

Hexana ships full IDE run-configuration support for WebAssembly modules and experimental debugging. As of 0.13 it can run under six runtimes — Wasmtime, WAMR, GraalWasm, wazero, Node.js, and the browser — and debug under all of them except GraalWasm and wazero. This page covers configuration, runtime selection, proposal detection, and the debuggers.

## Which runtimes does Hexana support?

| Runtime | Run | Debug | Notes |
|---|---|---|---|
| **Wasmtime** | Yes | Yes (experimental) | Debug requires LLVM 22.1 or newer; uses `lldb` against DWARF. |
| **WAMR** (WebAssembly Micro Runtime) | Yes | Yes (experimental) | Same LLVM/`lldb` requirement for debug. Added in 0.9. |
| **GraalWasm** (GraalVM) | Yes | No | Run-only. Built-in GraalVM image bundled; custom install supported. |
| **wazero** | Yes | No | Added in 0.13. Run-only; module execution only — individual function runs are not supported. |
| **Node.js** | Yes | Yes | Added in 0.11. Runs `node` with generated host glue; debug uses Node's built-in inspector. |
| **Browser** | Yes | Yes | Added in 0.11. Serves the module over a local HTTP server; debug drives **Chrome** via the Chrome DevTools Protocol. |

Node.js and browser debugging do not use DWARF/`lldb`; they attach over an inspector protocol and so do not require LLVM 22.1+.

## How do I configure a runtime?

1. Open **Settings → Build, Execution, Deployment → WASM Runtime**.
2. Choose a default runtime.
3. For each runtime you intend to use, provide the path:
   - **Wasmtime** — path to the `wasmtime` executable.
   - **WAMR** — path to `iwasm` (or your WAMR binary).
   - **GraalWasm** — path to a GraalVM home directory that includes the GraalWasm component. Leave empty to use Hexana's built-in GraalVM image.
   - **wazero** — path to the `wazero` CLI executable. Leave empty to resolve `wazero` from `PATH`.
   - **Node.js** — path to the `node` executable. Leave empty to resolve `node` from `PATH` (and common install locations). A run configuration may override the path and pass extra Node options.
   - **Browser** — no path needed for **Run**: Hexana serves the module from a local HTTP server and opens it in the IDE's configured browser. **Debug** requires **Chrome** (or a Chromium-based browser) because it attaches over the Chrome DevTools Protocol.

Hexana persists these in an application-level service (`WasmRuntimeSettings`).

## How do I run a .wasm file?

Three paths:

- **From the information bar** — open the `.wasm` in Hexana's editor and click **Run**. Hexana creates an ad-hoc run configuration on the fly via `WasmRunConfigurationProducer`.
- **From the Run menu** — `Run → Run…` → **+** → **WASM** → pick a `.wasm` and runtime.
- **From the Project tool window** — right-click a `.wasm` → **Run**.

The created configuration is of type `WasmRunConfigurationType` and is editable like any other IDE run configuration. Configuration options:

- Module file path (the `.wasm`).
- Runtime (override of the project default).
- Working directory.
- Program arguments passed to the WASM module.
- Environment variables (per the chosen runtime's conventions).

## How are WASM proposals handled?

Hexana 0.9 detects which WebAssembly proposals a module uses by inspecting its sections and instruction stream, and propagates the right flags to the runtime automatically. Detection covers:

- **Threads** (shared memory + atomics) — requires the runtime's `shared-memory` flag.
- **SIMD** (128-bit vector ops).
- **GC** (struct, array, ref types).
- **Tail Call**.
- **Exception Handling** (including Legacy EH `try`/`catch`/`throw`/`rethrow`/`delegate`/`catch_all`, added 0.8.2).
- **Reference Types** and **Bulk Memory** (rendered in WAT/MCP from 0.8.2).
- **Multi-Value** returns.
- **Component Model** (when the file is a component, not a core module).

Per-runtime flag translation lives in the runtime command-line builders (`WasmRunCommandLine`, `WamrCommandLineState`, `GraalWasmCommandLineState`). For Wasmtime this becomes `--wasm-features=<list>`. For WAMR, an equivalent flag set. For GraalVM, the WASM context options are set programmatically.

Hexana surfaces the detected proposals as **badges** in the editor's information bar so you can see which proposals are in play before running.

## Experimental debugging

Hexana 0.9 introduces an experimental WASM debugger registered via `WasmDebugRunner` and `xdebugger.breakpointType` (`WasmLineBreakpointType`).

### Requirements

- LLVM 22.1 or newer (for `lldb`).
- A debug-capable runtime — **Wasmtime** or **WAMR**.
- A `.wasm` file that includes DWARF debug information (typically a debug build from a producing toolchain — Rust `cargo build`, Emscripten `-g`, Clang `-g --target=wasm32`).

### Setting breakpoints

There are two places to set a breakpoint. Both work in the same session:

- **In a source file** (WAT, C, Rust and others): click in the gutter next to the line. The module needs debug information for that line. If LLDB finds no code for it, Hexana looks the line up in the module's debug information itself.
- **In WAT (virtualized)**, the view of the `.wasm` file: click in the gutter next to the instruction. This works without debug information.

What to expect with Wasmtime and WAMR:

- An invalid icon in the source file means that the breakpoint is not set. The reason is in the **Console** tab of the debug session, not in **Debugger Console**.
- A breakpoint on a line without code is not moved to the next line. It is shown as not set.
- WAMR applies changes at once. Wasmtime applies them when the program stops next. To apply them immediately, restart the debug session. This does not help in a session started with **Attach to Process**, because the program goes on without the debugger. There, set the breakpoint before attaching, or restart Wasmtime and attach again.
- Before attaching to Wasmtime, set at least one breakpoint that the program will reach. Without one there may be no next stop, and breakpoints that you add later never take effect.

### Running a debug session

Click **Debug** in the information bar, or use the existing **Debug** button on any `WasmRunConfiguration`. Under the hood:

1. `WasmDebugRunner` chooses the right command-line state (`WamrDebugCommandLineState` for WAMR; the Wasmtime debug command-line for Wasmtime).
2. `WasmDwarfInjector` resolves DWARF sections in the binary and feeds them to `lldb`.
3. `LldbCommunicator` brokers messages between the IDE's `XDebugProcess` (`WamrDebugProcess` or `WasmDebugProcess`) and the `lldb` instance.
4. `WasmBreakpointHandler` registers, removes, and updates breakpoints during the session.
5. `WasmDebuggerEvaluator` handles expression evaluation in the Variables / Watches panel.

### What works in 0.9

- Setting and clearing breakpoints on WAT lines.
- Step-over / step-into / step-out.
- Inspecting local variables when DWARF maps them.
- Pause and resume.

### Limitations of the DWARF/`lldb` debugger

- The debugger is **experimental** — expect rough edges, especially around step-into across host-function boundaries.
- GraalWasm does not support the DWARF/`lldb` debug runner.
- Source-line mapping requires DWARF; modules built without debug info cannot be source-stepped.
- Conditional breakpoints and watchpoints are not yet wired.
- In a component, a source line breakpoint works only if LLDB finds its line. Hexana looks lines up in core modules only.
- If the module names a source file that cannot be told apart from another file with the same name, the breakpoint is not set.

## Debugging under Node.js and the browser (0.11)

Node.js and browser runtimes use a different debug path from the Wasmtime/WAMR `lldb` debugger above — they attach over an **inspector protocol** rather than DWARF, so they do **not** require LLVM 22.1+.

- **Node.js** — Hexana launches `node` with the inspector enabled and attaches to it.
- **Browser** — Hexana serves the module over a local HTTP server and drives **Chrome** (or another Chromium-based browser) through the **Chrome DevTools Protocol**. Non-Chromium browsers can run a module but are not yet wired for debugging.

Start a session by selecting the Node.js or Browser runtime in the run configuration and clicking **Debug**.

## Debugging native programs of other language plugins

A plugin for a language that compiles to native code can leave debugging to Hexana. It implements the extension point `org.jetbrains.hexana.nativeDebugProvider` (experimental), and the **Debug** button and line breakpoints then work for its run configurations. A language plugin can also use its own breakpoint type, and its breakpoints then work with Hexana. No language plugin uses this yet.

### Requirements

- An IDE from 2026.2 on, on macOS or Linux. Windows is not supported, and neither is Android Studio, which lacks the platform's debug adapter support.
- `lldb-dap`. On macOS it comes with Xcode and its Command Line Tools (`xcode-select --install`); Hexana also finds Homebrew's `lldb` and `llvm`. On Linux install the `lldb` package of your distribution.
- To use another `lldb-dap`, put its path into the registry key `hexana.native.debugger.lldbDap` (**Help → Find Action → Registry…**).

### Limitations

- The program gets no input.
- The debugger always stops at crashes. This cannot be switched off. The console shows the reason, such as `Stopped: signal SIGABRT`; the Variables view has no entry for it.
- A breakpoint with a log expression prints the value and does not stop the program.
- On 2026.2, if `lldb-dap` refuses to start the program, for example because it is built for another architecture, the session stays empty. Press **Stop**.
- In a project opened through a symlink, a breakpoint is not hit if you add it during the session in another symlinked folder outside the content roots.
- If a project has both a folder and a symlink to it as content roots, the debugger shows files under one of the two paths only.

## How do I run on Windows?

Run configurations on Windows work the same way as on macOS and Linux: install the runtime, point Hexana at it in Settings, click **Run**. Breakpoint handling on Windows was made more reliable in **0.11** — if breakpoints did not bind for you on Windows previously, they should now.

## How does the run configuration find its dependencies?

`WasmDependencyResolver` resolves any sibling modules referenced by imports (e.g. a Component-Model component that imports from a peer module) and stages them into the working directory so the runtime can resolve them at instantiation time. This is most relevant for component-model files; for plain core modules it is a no-op.

## See also

- [`features.md`](features.md) — full feature reference.
- [`troubleshooting.md`](troubleshooting.md) — runtime issues, debug-session failures.
- [`settings.md`](settings.md) — the WASM Runtime settings page.
