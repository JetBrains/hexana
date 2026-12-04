# Hexana VS Code Extension – UI Acceptance Tests

Selenium-WebDriver–based acceptance tests for the Hexana VS Code extension,
powered by [vscode-extension-tester](https://github.com/redhat-developer/vscode-extension-tester).

## What These Tests Verify

- Opening a `.wasm` file activates the Hexana custom editor.
- The hex viewer renders binary content with correct byte values.
- The tab bar shows expected tabs (Summary, Exports, Imports, etc.).
- Clicking a hex byte updates the selection status bar with offset info.
- Switching to the Exports tab displays export rows for the `.wasm` module.
- Clicking an export row highlights the corresponding bytes in the hex view.
- Attaching to an externally started `node --inspect` process through the
  "Attach: pick a process" configuration (`fixtures/.vscode/launch.json`)
  and Hexana's process picker, then disconnecting leaves the process running.
- Updating the Hexana MCP server from the production downloads index installs
  and launches the native MCP server distribution for the current platform.
- A failed MCP archive download leaves no partial server directory, no version
  marker, and no stale download lock.
- Unit coverage for the MCP downloader/provider verifies release metadata
  handling, checksum failures, quiet background failures, cache reuse, disabled
  MCP registration, and resolved stdio server definitions.

## Prerequisites

1. **Node.js** `^22.23.4 || ^24.22.1 || >=26.12.1`, the range `selenium-webdriver` 4.54 (pulled in by
   vscode-extension-tester 8.30) accepts; the repository pins Node 22.23.4. It is declared in `engines.node`.
2. A pre-built extension `.vsix` at `../hexana-wasm-<version>.vsix` (version is read from `package.json`).
   Build it with:
   ```bash
   cd vscode-plugin && ./build-and-run-locally.sh
   ```
   or:
   ```bash
   ./gradlew :vscode-plugin:extension-lib:jsBrowserProductionWebpack
   ./gradlew :vscode-plugin:webview:jsBrowserProductionWebpack
   cd vscode-plugin && npm install && npm run compile
   npx @vscode/vsce package --allow-missing-repository
   ```
3. The production MCP UI acceptance path needs live network access to the
   downloads metadata endpoint and a published `native-executable` artifact for
   the current OS/architecture. Set
   `HEXANA_MCP_DOWNLOADS_RELEASES_INDEX_URL` to use staging or non-production
   downloads metadata during QA runs.

## Running the Tests

```bash
cd vscode-plugin/test
npm install
npm test
```

This will:
1. Compile the TypeScript test sources.
2. Download a compatible VS Code version and ChromeDriver.
3. Install the Hexana `.vsix` into the test VS Code instance.
   Right after that, the Mocha suites in `src/vsix/` run against the installed extension (its `out/` modules
   and Kotlin/JS `extension-lib.js`) under a mocked `vscode`, without a VS Code window. They cover what the
   TypeScript-only unit run can't load: attach endpoint resolution (process detection, listening-port
   discovery, DevTools tab choice).
4. Open a `.wasm` fixture file and run the Mocha test suite.

ExTester ≥ 8.25 always launches VS Code with `--disable-telemetry`, which forces
`vscode.env.isTelemetryEnabled` to `false` and would suppress the analytics the
fake-PostHog assertions check. `run-tests.ts` therefore starts the ExTester CLI with
`--require out/extesterPreload.js`, which replaces that flag with VS Code's extension-test logging-only mode
(`--extensionTestsPath` with a never-settling runner, `src/extesterLaunchArgs.ts`): Hexana still sees telemetry as
enabled and reports to the local fake PostHog server, while VS Code itself sends no telemetry to Microsoft.
Running `extest run-tests` directly skips that hook, so the `binary_opened` analytics
test will fail there.

For the faster MCP downloader/provider unit tests:

```bash
cd vscode-plugin
npm run test:unit
```

The MCP download-failure UI test uses the mock downloads-index path and runs only when
`../../mcp/server/build/distributions/server-<version>.zip`
exists. Build it first if you want that failure-path test to run:

```bash
./gradlew :mcp:server:distZip
```

On TeamCity, the Mocha run uses the checked-in TeamCity reporter from
`src/teamcity-reporter.ts`. It emits `testSuiteStarted`, `testStarted`,
`testFailed`, and `testFinished` service messages so the build results page
shows passed and failed VS Code tests instead of only the command-line step
status. Set `HEXANA_TEAMCITY_IGNORE_TEST_FAILURES=true` when each UI suite must
continue after a failed test and TeamCity's test-failure build condition should
own the final build status. The reporter still emits `testFailed`, but clears
Mocha's final test-failure count at the end of the run. The value must be
exactly `true`; without it, Mocha failures remain non-zero. Launch, compilation,
version-validation, and other failures outside the Mocha runner are unaffected
and remain non-zero.

## Test Fixtures

- `fixtures/test-exports.wasm` — a minimal 50-byte WebAssembly module
  with two exports (`memory` and `add`) used as the test subject.

## Project Structure

```
test/
├── .gitignore
├── .mocharc.js            # Mocha configuration (timeout, slow threshold)
├── package.json           # Test-specific dependencies
├── README.md              # This file
├── settings.json          # VS Code settings used during test runs
├── tsconfig.json          # TypeScript config for test sources
├── fixtures/
│   └── test-exports.wasm  # Wasm fixture with exports
└── src/
    ├── ui-test/
    │   ├── hexana.test.ts # Main editor acceptance test suite
    │   ├── mcp.test.ts    # MCP update/download acceptance test
    │   └── mcpFailure.test.ts # MCP failed-download acceptance test
    └── unit/
        ├── mcpServerDownloader.test.ts # Downloader edge cases
        ├── mcpServerProvider.test.ts   # VS Code MCP provider edge cases
        └── vscode-mock.ts              # Minimal VS Code API test double
```

## Notes

- These are **expensive integration tests** that launch a full VS Code
  instance. They are not part of the normal development build cycle.
- The test run creates temporary directories (`test-resources/`,
  `.test-extensions/`) for the downloaded VS Code and ChromeDriver binaries.
  These are excluded via `.gitignore`.
- On macOS, ChromeDriver may require you to allow it in System Settings →
  Privacy & Security before first run.
