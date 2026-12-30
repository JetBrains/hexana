# Hexana Driver UI Tests

This module contains end-to-end UI tests for the Hexana IntelliJ plugin using JetBrains IDE Starter + Driver.

> **Internal-only.** These tests run on JetBrains' internal CI: by default they download the IDE installer and the plugin
> from an internal TeamCity server and need credentials for it. They are not a contributor step.

## What It Does

- Downloads IDEA Ultimate installer from TeamCity.
- Resolves the Hexana plugin — either from a local ZIP or by downloading from TeamCity (see configuration below).
- Finds the UI-test probes ZIP built together with that plugin and stops if the two do not match.
- Installs both plugins into test IDE.
- Opens a local wasm project and verifies `hello.wasm` can be opened.
- Runs and debugs Wasm configurations with Wasmtime and Node.js: core modules (`_start`), exported functions
  (`--invoke`), component models, and DWARF breakpoint variable-inspection flows.
- Checks the "Wasm" debugger tab on a paused session: the paused function's disassembly with the current instruction
  highlighted, and step over/into/out moving that highlight one wasm instruction at a time.
- Runs a packaged-plugin MCP smoke through the framework MCP DSL and checks that Hexana tools are exposed through the
  real IDE MCP server.

## Test Framework

Use the shared Driver workflow helpers in `src/test/kotlin/org/jetbrains/hexana/ui/framework/HexanaUiDriverFramework.kt`
for normal IDE workflows:

- `hexanaIde(...)` creates the Starter context, launches the IDE with Driver, waits for IDE indicators, records the
  screen, and closes the IDE.
- Use `hexanaIde(..., configure = { ... })` for lifecycle setup such as run and indicator timeouts, raw context patches,
  global MCP enablement, and analytics wiring. Plugin source resolution stays inside `HexanaUiDriverTestSupport`.
- `HexanaIde` owns workflow-level actions such as opening a project file and waiting for editor tabs.
- `HexanaEditor` owns editor actions and state reads such as `snapshot()`, `searchState()`, and `watState()`.
- `HexanaEditorExpectations`, reached through `editor.expect { ... }`, owns common JUnit assertions such as
  `providerKind(...)`, `tabsContain(...)`, and `tabsDoNotContain(...)`.
- Settings tests should use `HexanaIde.hexanaSettings(...)` for standard settings-dialog navigation and assertions.
- `HexanaRunConfigurationDriverTest` now uses `hexanaIde(...)` plus the run/debug DSL entry points in
  `src/test/kotlin/org/jetbrains/hexana/ui/framework/HexanaWasmRunDsl.kt`.
- Run/debug console assertions read the full console editor document through Driver's `JEditorUiComponent.text`.
  `getAllTexts()` only observes rendered text and loses earlier output when the console scrolls.
- Keep the low-level launch/debug plumbing inside `HexanaRunConfigurationUiTestProbe` and the framework helpers, not
  in the visible test body. The breakpoint-inspection helper `org.jetbrains.hexana.run.WasmRunConfigTestHelper`
  lives with the probes in `idea-plugin/src/ui-tests-framework/kotlin`.
- `HexanaWasmDebuggerTabDriverTest` drives the paused-session debugger DSL in `HexanaWasmRunDsl.kt`. Selecting the
  "Wasm" tab is a Driver click, because only the production `ContentManagerListener` switches stepping to wasm
  instruction granularity; start-paused, step, and stop go through `WasmRunConfigTestHelper`, which calls the same
  `XDebugSession` entry points as the debugger toolbar actions.
- Packaged MCP tests should use `HexanaIde.withGlobalMcpClient { ... }`. The helper owns IDE MCP server URL resolution,
  transport fallback, project-path headers, and connection retry, while tests keep the real MCP client calls visible.

Tests should not call `driver.utility(...)`, framework `@Remote` interfaces, `singleProject()`, IDE services, or run
content plumbing for normal Hexana workflows. Add or extend a framework helper instead, then keep the test body focused
on the user-visible behavior or the product state being asserted. Direct low-level Driver calls are still appropriate
inside framework files and in one-off experiments while designing a stable helper.

Use plugin-side `@Remote` probes when Driver cannot observe a stable Swing component tree. Hexana's editor surface is
mostly Compose and virtualized content, so tests use the hybrid approach:

- Driver still owns the user workflow: launch IDE, open files, wait for tabs, read console text from standard IDE UI.
- `HexanaEditorUiTestProbe` comes from `idea-plugin/src/ui-tests-framework/kotlin`, is packaged into the companion plugin
  `org.jetbrains.hexana.uitest` and is exposed to tests through `HexanaEditorUiTestProbeRef`.
- The probe reports product-level state such as provider kind, available Hexana tabs, cursor offset, search state, and
  WAT conversion state.
- The MCP smoke test verifies Hexana through the real MCP client path while the framework owns the IDE service and
  transport details.

Keep probe methods small and assertion-oriented. They should expose state that is already meaningful to the product
instead of recreating UI rendering checks in the test process.

## Extending The Framework

Start from the public test DSL, not from remote helpers:

- Lifecycle setup belongs in `hexanaIde(...)`, `HexanaIdeConfiguration`, or `HexanaUiDriverTestSupport` when it affects
  Starter context creation, IDE launch timeouts, global MCP enablement, analytics, plugin ZIP resolution, or IDE
  artifact resolution.
- Editor workflows belong in `HexanaIde` and `HexanaEditor`. Keep Driver in charge of stable user actions, and keep raw
  product state available through typed reads like `snapshot()`, `searchState()`, and `watState()`.
- Common editor assertions belong in `HexanaEditorExpectations`. Prefer the typed concepts `HexanaProviderKind` and
  `HexanaEditorTab`; string fallbacks are acceptable for dynamic tabs such as `.debug_*`.
- MCP workflows belong in `HexanaMcpDsl.kt` and should enter through `HexanaIde.withGlobalMcpClient { ... }`.
- Probes belong under `idea-plugin/src/ui-tests-framework/kotlin`. They go into the companion plugin, so the tests run the
  same plugin ZIP that users get; keep them tiny and limited to state observation or narrow unavoidable setup that cannot
  be driven reliably through UI.

## Compose Accessibility Names

Add a Compose accessibility name when a test needs to locate or activate a real user-facing control through Driver and
there is no stable existing IDE component or action for it. Good candidates are named buttons, toggles, fields, or menu
items that represent durable user workflows.

Do not add accessibility names just to make internal Compose layout nodes observable, to expose table data, or to assert
virtualized rendering details. For Hexana's Compose editor panels, prefer a plugin-side `@Remote` probe for product
state and keep Driver interaction at workflow boundaries.

## What Not To Test With Coordinates Or Pixels

Do not test Hexana behavior by clicking fixed screen coordinates or asserting pixels, screenshots, row heights, scroll
offsets, colors, font metrics, or exact virtualized table positions. These are fragile across IDE builds, platforms,
themes, scaling, font settings, and Compose implementation details.

Prefer stable Driver selectors for standard IDE chrome, accessibility names for durable product controls, and
plugin-side probes for Hexana editor state.

## Run

From repository root, compile the UI-driver tests without launching an IDE:

```bash
./gradlew :ui-driver-tests:compileTestKotlin
```

Run the full UI-driver suite through the same Gradle aggregator used by TeamCity:

```bash
HEXANA_USE_LOCAL_PLUGIN=true HEXANA_LOCAL_PLUGIN_ZIP=/path/to/hexana.zip \
  ./gradlew :ui-driver-tests:teamcityUiDriverTests
```

Useful focused runs:

```bash
./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaWasmProjectDriverTest

./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaRunConfigurationDriverTest

./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaWasmDebuggerTabDriverTest

./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaEditorSurfaceSmokeTest

./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaSettingsSmokeTest

./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.framework.HexanaUiDriverFrameworkSmokeTest

./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaMcpPackagedSmokeTest
```

Focused run/debug UI tests are optional for normal code review because they launch a packaged IDE and require one plugin
source mode to be configured, for example `HEXANA_USE_LOCAL_PLUGIN=true HEXANA_LOCAL_PLUGIN_ZIP=/path/to/hexana.zip`.
When validating run/debug behavior specifically, run:

```bash
HEXANA_USE_LOCAL_PLUGIN=true HEXANA_LOCAL_PLUGIN_ZIP=/path/to/hexana.zip \
  ./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaRunConfigurationDriverTest
```

## TeamCity Pickup

`ui-driver-tests/build.gradle.kts` registers `teamcityUiDriverTests`, which depends on the module's normal `test` task.
The Hexana TeamCity `UI Driver Tests` build runs that aggregator when it is present. To add a UI-driver test for CI,
put a JUnit 5 test class under `ui-driver-tests/src/test/kotlin`, use the normal `@Test` methods, and keep the existing
`@Tag("hexana")` convention. No TeamCity DSL change is needed for a new class in this module unless the build itself
needs new environment variables or artifacts.

The build that publishes the plugin ZIP must also publish `idea-plugin/build/ui-test-probes/ui-test-probes.zip`. Tests that
download the plugin take the probes from the same build and stop before the IDE starts when they are missing. Plugin ZIPs
built before the probes became a companion plugin have no probes ZIP: test them with the tests of their own commit.

### Plugin source (mutually exclusive — exactly one must be enabled)

| Variable | Default | Description |
|---|---|---|
| `HEXANA_USE_LOCAL_PLUGIN` | disabled | Use a local plugin ZIP. Requires `HEXANA_LOCAL_PLUGIN_ZIP` to be set. |
| `HEXANA_DOWNLOAD_PLUGIN` | disabled | Download the plugin from TeamCity. Requires `HEXANA_PLUGIN_BUILD_TYPE`. |

Truthy values: `true`, `1`, `yes` (case-insensitive). If both are enabled or neither is enabled, the test fails with a clear error.

| Variable | Default | Description |
|---|---|---|
| `HEXANA_LOCAL_PLUGIN_ZIP` | — | Absolute or relative path to a locally built plugin ZIP. Required when `HEXANA_USE_LOCAL_PLUGIN` is enabled. |
| `HEXANA_LOCAL_PROBES_ZIP` | `../ui-test-probes/ui-test-probes.zip` next to the folder of the plugin ZIP | Path to the probes ZIP built together with the local plugin ZIP. `./gradlew :idea-plugin:buildPlugin` puts it in the default place, so set this only when the plugin ZIP was copied elsewhere. |
| `HEXANA_PLUGIN_BUILD_TYPE` | — | TeamCity build configuration ID that publishes the plugin ZIP. Required when `HEXANA_DOWNLOAD_PLUGIN` is enabled; the run fails naming the variable if it is missing. |
| `HEXANA_PLUGIN_BUILD_NUMBER` | latest | When downloading: target a specific TeamCity build number instead of the latest successful build. |

Examples:

```bash
# Use a local plugin
HEXANA_USE_LOCAL_PLUGIN=true HEXANA_LOCAL_PLUGIN_ZIP=/path/to/hexana.zip \
  ./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaWasmProjectDriverTest

# Download latest plugin from TeamCity
HEXANA_DOWNLOAD_PLUGIN=true \
  ./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaWasmProjectDriverTest

# Download plugin from a specific build
HEXANA_DOWNLOAD_PLUGIN=true HEXANA_PLUGIN_BUILD_NUMBER=123 \
  ./gradlew :ui-driver-tests:test --tests org.jetbrains.hexana.ui.HexanaWasmProjectDriverTest
```

### Other environment variables

- `-PtestIdeType=<type>` or `HEXANA_IDE_TYPE`: IDE product to launch. Supported values include
  `IntellijIdea`, `WebStorm`, `CLion`, and `PyCharm`. Defaults to `IntellijIdea`.
- `-PtestIdeVersion=<version>` or `HEXANA_IDE_VERSION`: public IDE version to download.
- `HEXANA_IDE_BUILD_NUMBER`: public IDE build number to download. Set only one of `HEXANA_IDE_VERSION` or
  `HEXANA_IDE_BUILD_NUMBER`.
- `HEXANA_LARGE_WASM`: path to a large `.wasm` module for `HexanaLargeWasmResponsivenessTest`. Defaults to the
  bundled USD wasm64 fixture (`testData/fixtures/usdviewweb.wasm.gz`, decompressed to `build/fixtures/` on
  first use; see `testData/fixtures/README.md` for provenance).
- `HEXANA_IDE_BUILD_TYPE`: TeamCity IDE installer build configuration ID. Required when neither a public IDE version
  nor a public build number is set; there is no default, and the run fails naming the variable if it is missing.
- TeamCity credentials (used when guest auth cannot access a private build configuration):
  - `TEAMCITY_USERNAME` + `TEAMCITY_PASSWORD`
  - or Java system properties `teamcity.user` + `teamcity.token`
  - or local file `teamcity.local.properties` in project root (path can be overridden with `HEXANA_TEAMCITY_PROPERTIES`):
    - `teamcity.user=...`
    - `teamcity.token=...`
