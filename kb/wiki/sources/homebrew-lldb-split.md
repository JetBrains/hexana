# Homebrew moved LLDB out of the `llvm` formula (2026-12-03)

**Fact.** Current Homebrew `llvm` (23.x) no longer contains `lldb` or `lldb-dap`. `brew info llvm` says: "LLD and LLDB
are now provided in separate formulae: `brew install lldb`". The standalone formula installs into
`<prefix>/opt/lldb/bin` (`/opt/homebrew` on Apple Silicon, `/usr/local` on Intel). Machines with a recent `llvm` but
no `lldb` formula therefore have no Homebrew LLDB at all. Apple's Xcode `lldb-dap` (reachable only through
`xcrun -f lldb-dap`, not `/usr/bin`) lacks the Wasm process plugin, so it is not a substitute.

**Lookup order in both plugins.** Standalone `opt/lldb/bin`, then pre-split `opt/llvm/bin`, then `/usr/bin`.
- IntelliJ: `WasmDebugRunner.resolveMacOsLldbPath` (`WasmDebugRunnerLldbResolutionTest`).
- VS Code: `vscode-plugin/src/macOsLldbPaths.ts`, used by `resolveLldbDapPath`/`resolveLldbPath` in
  `LldbDapDebugAdapter.ts`, with tests in `test/src/unit/macOsLldbPaths.test.ts`. The install hint is `brew install lldb`.

**Symptom when missing.** VS Code shows "Cannot start debug session: `lldb-dap` was not found", then "Couldn't find
a debug adapter descriptor for debug type 'wasm'". The DWARF/Wasmtime UI tests time out on `.debug-toolbar`.
See [[sources/extester-disable-telemetry]].
