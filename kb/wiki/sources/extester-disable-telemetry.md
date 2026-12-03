# ExTester ≥ 8.25 silences extension analytics in VS Code UI tests (2026-12-03)

**Symptom.** After `3e3b1b3d` (npm-audit fix for `vscode-plugin/test`, which moved `vscode-extension-tester`
8.24.0 → 8.30.0), `Hexana Wasm Editor – Acceptance Tests / Opening a .wasm file / should send binary_opened analytics
event` failed in both the main and "Java hidden" runs: the fake PostHog server never received `binary_opened`.

**Cause.** Since 8.25.0, ExTester's `VSBrowser.launch` (`out/browser.js`) always passes `--disable-telemetry` (along
with `--disable-updates` and `--disable-experiments`) to VS Code. That forces `vscode.env.isTelemetryEnabled === false`,
whatever `telemetry.telemetryLevel` says in `test/settings.json`. `isHexanaTelemetryEnabled()` (`vscode-plugin/src/extension.ts`)
correctly gates analytics on that value, so nothing was sent. The flag is hardcoded, and no ExTester option removes it.

**Fix.** Keep the audited ExTester version. `run-tests.ts` starts the ExTester CLI with
`node --require out/extesterPreload.js`. The preload patches `selenium-webdriver/chrome` `Options.prototype.addArguments`
(resolved from ExTester's own directory) to drop `--disable-telemetry`; see `test/src/extesterLaunchArgs.ts`. This
works because ExTester launches the browser and runs Mocha in the CLI process. Pinning back to 8.24 would restore the
vulnerable vsce 3 / glob / tar chain.

**Related dependency notes.**
- The `glob 14.0.7`, `minimatch 11.0.10` and `tar 8.0.5` overrides are required: every tar 7.x, minimatch < 11.0.8 and
  glob < 14.0.6 is flagged by npm audit, and ExTester/Mocha only declare those older majors.
- Mocha 10 calls `require('minimatch')(…)` as a function. Under the minimatch 11 override that would throw on any
  `--exclude`. Mocha 12 uses the named-export API, so it was upgraded with the overrides.
- Mocha 12 is ESM-only at its entry point. ExTester `require`s it, so Node ≥ 22.12 (`require(esm)`) is needed.

**Verification (2026-12-03, macOS arm64, same VSIX).** A local VSIX needs a key or analytics stays off and
`binary_opened` can never pass. Build it with `-Phexana.posthog.apiKey=test-key`; the placeholder only reaches the
fake server.
- Old deps (extester 8.24, VS Code 1.131): `binary_opened` ✔; DWARF/Wasmtime debug tests ✘ (2).
- New deps + preload (extester 8.30, VS Code 1.148): `binary_opened` ✔; DWARF/Wasmtime debug test ✘ (1).
- The Wasmtime debug failure (`.debug-toolbar` never appears, "Couldn't find a debug adapter descriptor for debug type
  'wasm'") already happens before the upgrade on this machine. It is environment-specific and not caused by the
  dependency bump.
