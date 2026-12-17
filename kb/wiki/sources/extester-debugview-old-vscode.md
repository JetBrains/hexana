# ExTester `DebugView.selectLaunchConfiguration` fails on old VS Code (2026-12-16)

**Symptom.** `Hexana Wasm attach – Node.js inspector / attaches through the process picker and detaches on stop`
failed in the VS Code compatibility matrix on `[Linux, 1.102.0]` with "Launch configuration 'Attach: pick a process'
could not be selected". The screenshot shows the Run and Debug dropdown open, listing that configuration.

**Cause.** `vscode-extension-tester` 8.30 declares `supportedVersions` 1.146–1.148. Its `DebugView.openLaunchDropdown`
waits for option rows inside `.context-view` using the version's locators (`menuitemcheckbox` rows from 1.129, `<option>`
before). VS Code 1.102 renders neither inside the context view, so selection never succeeds. 1.102 is the extension's
`engines.vscode` minimum, so dropping it would mean raising that minimum.

**Fix.** `vscode-plugin/test/src/ui-test/attach.test.ts` starts the configuration through the command palette
("Debug: Select and Start Debugging") and picks it in the quick pick, which works across versions. Prefer
command-palette + `InputBox` flows over view-specific ExTester page objects for tests that run in the compatibility
matrix.

Related: [[sources/extester-disable-telemetry]], [[entities/wasm-debugger-attach]].

## Variables section on small windows (2026-12-17)

The DWARF breakpoint tests in `run-configurations.test.ts` failed on every macOS matrix version with "Expected
variable 'b' to be visible. Found: wasm-expression-stack, stack, 0, 1, Locals, a". The VS Code window on the macOS
agents is about 1024×675; the Variables tree is virtualized and renders only rows that fit, and the expanded
`wasm-expression-stack` scope (listed before `Locals`) pushed `b` out of view. `showLocals()` in that file collapses
the Watch and Call Stack sections and every top-level scope except `Locals`, then expands `Locals`. Rule: tests that
read a virtualized tree via `getVisibleItems()` must make the rows they need visible first.
