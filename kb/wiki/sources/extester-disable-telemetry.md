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
(resolved from ExTester's own directory) to **replace** `--disable-telemetry` with VS Code's extension-test
*logging-only* mode: `--extensionTestsPath=<host>/keepalive.js` plus `--extensionDevelopmentPath=<host>`. The host is a
no-op extension whose runner never settles, so VS Code doesn't exit; see `test/src/extesterLaunchArgs.ts`. This works
because ExTester launches the browser and runs Mocha in the CLI process. Pinning back to 8.24 would restore the
vulnerable vsce 3 / glob / tar chain.

*Why not just strip the flag (the first version, flagged by AI review).* The extension host's `isTelemetryEnabled` is
`level === 3`, i.e. only `telemetry.telemetryLevel: "all"`. That setting would also make VS Code send its own product
telemetry to Microsoft from CI. In VS Code 1.148 every Microsoft 1DS sender (shared process, agent host) is created only
when `!isLoggingOnly(product, env)`, and `isLoggingOnly` is true whenever `extensionTestsLocationURI` is set. So logging-only
mode keeps Hexana's consent check `true` (its events go to the local fake PostHog) while VS Code sends nothing.
ExTester's `--hidden_window` mode uses the same argument pair, and the preload keeps any paths ExTester already set.
ExTester still prints a "telemetryLevel has no effect" warning; it is stale under the preload.

**Related dependency notes.**
- The `glob 14.0.7`, `minimatch 11.0.10` and `tar 8.0.5` overrides are required: every tar 7.x, minimatch < 11.0.8 and
  glob < 14.0.6 is flagged by npm audit, and ExTester/Mocha only declare those older majors.
- Mocha 10 calls `require('minimatch')(…)` as a function. Under the minimatch 11 override that would throw on any
  `--exclude`. Mocha 12 uses the named-export API, so it was upgraded with the overrides.
- Node range: `selenium-webdriver` 4.54 (required by ExTester 8.30) accepts `^22.23.4 || ^24.22.1 || >=26.12.1`. It is
  declared in `test/package.json` `engines.node`; Mocha 12 (ESM entry, `require(esm)`) fits inside it.

**Verification (2026-12-03, macOS arm64, same VSIX).** A local VSIX needs a key or analytics stays off and
`binary_opened` can never pass. Build it with `-Phexana.posthog.apiKey=test-key`; the placeholder only reaches the
fake server.
- Old deps (extester 8.24, VS Code 1.131): `binary_opened` ✔; DWARF/Wasmtime debug tests ✘ (2).
- New deps + preload (extester 8.30, VS Code 1.148): `binary_opened` ✔; DWARF/Wasmtime debug test ✘ (1).
- The Wasmtime debug failure (`.debug-toolbar` never appears, "Couldn't find a debug adapter descriptor for debug type
  'wasm'") already happens before the upgrade on this machine. It is environment-specific and not caused by the
  dependency bump.
- Logging-only launch (2026-12-03, all groups except run-configurations, which needs `brew install lldb` here): main 8 ✔,
  Java-hidden 7 ✔ (both include `binary_opened`), telemetry-disabled 1 ✔. ChromeDriver launch args contain the
  `--extensionTestsPath`/`--extensionDevelopmentPath` pair and no `--disable-telemetry`.
