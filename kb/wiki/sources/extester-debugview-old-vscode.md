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
