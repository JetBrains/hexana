# plugins-shared Module

Read the root `AGENTS.md` first, then this file.

## What This Module Contains

Shared, pure-Kotlin utility logic used by both `idea-plugin` and `vscode-plugin:webview`.  
This module has **no UI framework dependency** — no Compose Desktop, no Compose HTML, no IntelliJ Platform APIs.

The module provides:

- **Component description formatting** (`ComponentDescriptionFormat.kt`) — string representations for component sort indices and extern descriptions.
- **Wasm type formatting** (`WasmTypeFormat.kt`) — value type names, export/import kind labels, signature resolution and formatting.
- **Component resolve utilities** (`ComponentResolveUtil.kt`) — WASI CLI run detection, component function export detection, invoke name resolution, component type utilities, and the one decision whether a view may offer Run for an export.
- **Component display entries** (`ComponentDisplayEntries.kt`) — the readable imports and exports of a component with an unreadable entry, and the texts that mark such a list as incomplete. For views only; code that answers a question about the whole component uses the strict provider lists.
- **WAT text generation** (`WatTextGenerator.kt`) — structural WAT-like text output from parsed core Wasm and component-model binaries.
- **Wasm run utilities** (`WasmRunUtil.kt`) — runtime import detection, component import/export name extraction, binary type detection, version-name splitting.
- **Wasm dependency resolver** (`WasmDependencyResolver.kt`) — platform-independent filesystem-based component dependency resolution with `WasmFileSystem` abstraction; used by both `idea-plugin` (JVM `java.io.File` adapter) and `vscode-plugin:extension-lib` (Node.js adapter). Only a component that was read completely can be a dependency; `DependencySearchMessage.kt` holds the warning about skipped files that both products show.
- **Wasm runtime resolver** (`WasmRuntimeResolver.kt`) — platform-agnostic runtime executable resolution (maps runtime identifiers to executable paths) and unified runtime command-line dispatcher; used by both `idea-plugin` and `vscode-plugin:extension-lib` to avoid duplicating the runtime → executable mapping logic.
- **Wasm component composer** (`WasmComponentComposer.kt`) — platform-agnostic component composition orchestration using `wasm-tools compose` / `wac plug` with iterative multi-pass support; defines `ProcessRunner`, `ToolResolver`, and `ComposerFileAccess` abstractions that each platform implements. Used by both `idea-plugin` (JVM `ProcessBuilder` adapter) and `vscode-plugin:extension-lib` (Node.js `child_process` adapter).
- **Import stub generation** (`WasmImportStubGenerator.kt`, `WasmBinaryWriter.kt`) — generates stub Wasm modules for missing imports.
- **Table tab descriptors** (`TabDescriptor.kt`) — UI-free `TableTabDescriptor`, `ColumnDescriptor`, `CellValue`, `ColumnWidth`, `RowActionDescriptor`, `RowContextMenuItemDescriptor`, and `TableTabsProvider` abstraction for table-based editor tabs; consumed by both `idea-plugin` and `vscode-plugin` to render Data, Exports, Imports, Functions, Custom, and Modules tabs without duplicating format-specific logic. The descriptors carry optional action hooks (per-row action buttons, context menu items, custom row click handlers) that the consuming platform attaches via an enrichment step before rendering.
- **Wasm table tabs** (`WasmTableTabs.kt`, `WasmComponentTableTabs.kt`) — `TableTabsProvider` implementations for core Wasm and component-model Wasm binaries.
- **Native table tabs** (`NativeTableTabs.kt`, `NativeTableTabFormatting.kt`) — `TableTabsProvider` implementation and shared formatting helpers for ELF (Headers/Sections/Segments/Symbols/Functions/Relocations/Imports/Exports/Strings), Mach-O (Headers/Load Commands/Segments/Sections/Symbols/Dynamic Symbols/Dylibs/Relocations/Strings), Fat Mach-O (Universal/Slices), PE (Headers/Sections/Imports/Exports/Relocations/Debug/Symbols/Strings), COFF (Symbols/Strings), and archive (Strings) structure tabs.
- **Diff providers** (`diff/`) — `BinaryDiffProvider` and `BinaryDiffProviderRegistry`, the diff counterpart of
  `TableTabsProvider`. A provider sniffs a `BinaryDiffInput` pair and returns a `BinaryDiffSession`: the diff tabs
  (each a lazily computed `DiffTabContent` whose table is an ordinary `TableTabDescriptor`, tinted through
  `rowTintProvider`), an optional banner, and an optional `DiffDetailSource` rendering the selected `DiffItemRef`
  side by side. `WasmModuleDiffProvider` (Size Impact / Entities / Dispatch + WAT), `WasmComponentDiffProvider`
  (submodules, opened through `DiffOpenRequest`), and `NativeDiffProvider` (section size impact, plus per-function code diff for ELF / Mach-O / COFF in `NativeFunctionDiff.kt`; the instruction decoder is host-supplied through `BinaryDiffHost`). Rendered by
  `idea-plugin`'s `BinaryDiffEditorView` and `web-ui`'s `BinaryDiffView`; see `kb/wiki/entities/binary-diff-provider.md`.
- **Android emulator run** (`AndroidEmulatorRun.kt`) — pure logic behind the APK "Run" button: SDK root candidates and tool paths, `adb`/`emulator`/`aapt` arguments, output parsing, and user-facing messages. Hosts own process execution: `idea-plugin`'s `android/ApkEmulatorRunner.kt` (synchronous, background `Task`) and `vscode-plugin`'s `src/apkRunner.ts` via `extension-lib`'s `AndroidEmulator.kt` exports (async `execFile`).
- **LLDB output parsing** (`LldbOutputParser.kt`) — pure parsers for LLDB stop events, expression results, frame locations, function names, and WAMR debug support detection; used by both `idea-plugin` and `vscode-plugin:extension-lib`.
- **DWARF path matching** (`DwarfPathMatcher.kt`) — platform-agnostic utilities for matching DWARF debug-info file paths against IDE/editor breakpoint paths, compilation-unit path heuristics, crate name extraction, and CU hash suffix stripping; used by both `idea-plugin` and `vscode-plugin:extension-lib`.
- **DWARF outline** (`DwarfOutline.kt`) — the row model behind the `.debug_abbrev`, `.debug_info` and
  `.debug_line` editor tabs: `DwarfOutlineNode` (stable path-derived id, label, hex byte range, deferred
  children), `dwarfOutlineSections` (a cheap section probe that parses nothing, so naming a tab is free),
  the three per-section builders, and `dwarfSearchIndex` for whole-tree find-and-jump. The label strings are
  the contract — both the IntelliJ Jewel tree and the VS Code virtualized tree render exactly these, and
  `DwarfOutlineTest` pins them. Children providers are pure and un-memoized; hosts cache.
- **CDP source location resolver** (`CdpSourceLocationResolver.kt`) — platform-agnostic DWARF-based source file + line ↔ Wasm byte offset resolver for CDP debug adapters; used by both `idea-plugin` and `vscode-plugin` to translate breakpoint positions and stack frame locations.
- **Wasm source lines** (`WasmSourceLines.kt`): source file + line ↔ Wasm byte offset for `idea-plugin`'s Wasmtime and WAMR sessions. Unlike the CDP resolver it corrects the address shift of `wasm-tools`, and gives a reason instead of an uncertain address.
- **Runtime compatibility** (`features/`) — the WebAssembly feature catalog and the runtime
  compatibility model. `WasmFeatureCatalog.kt` parses WebAssembly's `features.json` (the
  four-way `status` union from its schema, plus the `[status, note]` wrapper) leniently, so
  an upstream schema addition degrades rather than breaking an installed Hexana;
  `WasmFeatureVersions.kt` compares the dotted-numeric version strings that file uses;
  `RuntimeTargets.kt` owns the `.hexana/runtimes.json` format and the `HEXANA_PROJECT_DIR`
  constant; `FeatureCatalogRefresh.kt` holds the pure TTL/fallback decisions each host's
  fetcher applies; `WasmRuntimeCompatibility.kt` turns detected `WasmProposal`s plus declared
  targets into per-runtime verdicts; `RuntimeRequirement.kt` sums those verdicts up as the
  minimum version line per runtime. `WasmCompatibilityTableTab.kt` builds the Compatibility
  tab from both. A new proposal that lives only in a custom section also belongs in
  `isCustomSectionOnly` in `RuntimeRequirement.kt`, because a runtime may ignore it. Every proposal maps to an upstream feature key through
  `WasmProposal.featureId`, pinned in both directions by `WasmFeatureCatalogTest`.
- **Binary inspections** (`inspections/`, `ProblemsTableTab.kt`) — the one place a problem about a binary is decided.
  `BinaryProblem` (inspection id, stable `code`, `ProblemSeverity`, kind, message, optional byte range / `funcIdx`) is
  what every host renders; `BinaryInspection` implementations (`WasmParseProblemsInspection`,
  `NativeParseDiagnosticsInspection`, `WasmRuntimeCompatibilityInspection`) are listed in `BinaryInspectionRegistry` and
  run by `inspectBinary`. `BinaryProblemsTableTabsProvider` (registered last in `TableTabsProviderRegistry`) builds the
  Problems tab for every format; the IntelliJ and VS Code toolbar count badges and the `inspect-binary` CLI / MCP tool
  (via `mcp/core`'s `readBinaryInspections`) read the same `inspectBinary` result. See
  `kb/wiki/entities/binary-inspections.md`.
- **Scripting API** (`scripting/`) — the single definition of the custom script tab surface. `ScriptValue.kt` is a
  host-neutral lazy value tree; `ScriptBinaryApi.kt` builds the `binary` global from a `BinaryProvider` (reusing
  `fileTypeDescription`, `structureRanges`, and `TableTabsProviderRegistry` so `binary.tab(name)` reads the same tables
  the UIs render); `ScriptOutput.kt` owns `print`/`table`/`row`; `ScriptGlobals.kt` assembles every global a host binds and defines
  `open(path)` over the host-supplied `ScriptBinaryOpener`; `ScriptOutputBlocks.kt` segments a script's output
  lines back into the text and table blocks a script tab renders, and filters them; `ScriptApiReference.kt` is the
  source of truth for the documentation. `ScriptValueJs.kt` (jsMain) binds the tree into plain JS objects for the
  browser hosts; the GraalJS adapter lives in `mcp:scripting`.

## Scripting API Rules

The point of `scripting/` is that the IntelliJ plugin, the VS Code webview, the webapp worker, and the `run-script` CLI
all bind one definition. Before this existed each host hand-maintained its own wrappers and exposed a different `binary`.

- Add or change a script member in `ScriptBinaryApi.kt` only, then document it in `ScriptApiReference.kt`. Never add one
  in a host adapter.
- Hosts bind exactly what `scriptGlobals` returns, never a global of their own, so a global cannot exist in one host and
  be missing in another. A global that needs something only the host can do takes a policy, the way `open(path)` takes
  `ScriptOpenPolicy`: `Inline` where the host reads the file inside the call (JVM), `Deferred` where it answers out of
  band and the value is fed back (the VS Code webview, whose driver resumes the script's generator), `Unsupported` where
  it cannot at all (the web app) — and there it stays *bound* and fails with a message, because an unbound `open` in a
  browser resolves to `window.open`.
- `ScriptYieldTransform` distinguishes the two rewrite kinds for a reason: an output call only needs a `yield` prefix,
  but a suspending call's *value* is the point, and `yield` binds looser than member access — `yield open(p).size` reads
  `.size` off the request. Suspending calls are wrapped, `(yield open(p))`. It also skips rewriting inside nested
  function bodies, since `yield` is illegal there.
- `ScriptApiReferenceTest` compares the documented globals against `scriptGlobals`, so a new global fails the build until
  it is documented, exactly as a new `binary` member does.
- `ScriptApiReferenceTest` asserts the documented shapes match what `scriptBinaryApi` exposes, in both directions. A new
  member fails the build until it is documented — that is intentional.
- Do not claim a curated name that already exists on a `BinaryProvider` (`sections`, `functions`, `imports`, `exports`,
  `header`, `symbols`). Those resolve through the fall-through to the format-specific provider, and shadowing one would
  silently change its shape for existing scripts.
- Keep `Obj` members and `Arr` elements lazy. A `Functions` table can have hundreds of thousands of rows.
- Output layout belongs in `ScriptOutputBlocks.kt`, not in a host renderer. Segmentation is derived from the line
  stream because that stream is all some hosts receive (the webapp worker posts lines over a message channel; the CLI
  and MCP tool return lines as their documented result shape), so deriving it keeps every host laying output out the
  same way. Host renderers decide only how a text or table block *looks*.

## Diff Rules

- A format's diff tabs, row labels, summaries, key → `DiffItemRef` parsing, and detail rendering belong in a
  `BinaryDiffProvider` here. Hosts render sessions and never branch on a format, so a new provider, tab or detail
  pane appears in IntelliJ and VS Code at once.
- Keep `compute` and `render` synchronous and UI-free; hosts decide the threading (IntelliJ runs them on
  `Dispatchers.IO`, the single-threaded webview inline).
- A row that navigates returns a `DiffOpenRequest` through `DiffTabContext.open` rather than calling a host API.
- A capability only a host can supply (the native disassembler) goes on `BinaryDiffHost`, optional, with a degraded
  path when absent — never a host-specific branch in a provider.

## Inspection Rules

- A new warning or error about a binary is a `BinaryInspection` registered in `BinaryInspectionRegistry` — never a
  host-side banner, badge or table. That is what puts it in the IntelliJ and VS Code Problems tab, both toolbar badges,
  the webapp worker, and `hexana-cli inspect-binary` at once.
- `inspect` must be pure and must not throw on a malformed binary; `inspectBinary` still turns a throw into an
  `inspection.failed` warning, because a silently missing inspection reads like a clean file.
- `mayReport` is only a cheap tab-advertisement guess: it may say `true` for a clean binary, never `false` for one with
  problems, and must not force a lazy parse.
- `code` values are a public contract (SARIF fingerprints and `properties.code`, MCP/CLI JSON). Do not rename one.
- Problems that need something only a host has (script check findings, which need GraalJS) are not inspections; the
  host passes them as `InspectionContext.hostProblems` / `TableTabsContext.hostProblems`.
- Hosts contribute navigation only, through `TableTabsContext.problemNavigator`; the tab's rows, columns and menus stay
  here.

## KMP Targets

- JVM (consumed by `idea-plugin` and `mcp:scripting`)
- JS (consumed by `vscode-plugin:webview`, `web-ui`, and the `webapp` parser worker)
- WasmJS

`src/jsMain` holds the JS-only scripting binder; everything else is `commonMain`.

## Dependencies

- `:wasmParser`
- `:binaryProvider`
- `:encdec`
- `:debugInfo:dwarf`
- `:disassembly:core` (`api` — `BinaryDiffHost` exposes its `Disassembler`)

## Runtime Compatibility Rules

- `.hexana/runtimes.json` is read and written by both the IntelliJ plugin and the VS Code
  extension, and is committed to version control. That is the whole point of it: a project
  declares its target runtimes once. So `parseRuntimeTargets` stays lenient (a hand-edited or
  half-merged file must degrade to "nothing declared", never surface an error on file open)
  and `serializeRuntimeTargets` stays byte-stable (re-saving an unchanged selection must not
  dirty the file).
- `features/features.json` is a committed snapshot of upstream, compiled into a checked-in
  Kotlin constant because `wasmJs` has no convenient resource loader. It is the offline
  fallback only — at runtime each host prefers its own ETag-validated cache. Refresh it with
  `./gradlew :plugins-shared:updateBundledWasmFeatures` in the same change that replaces the
  JSON; `verifyBundledWasmFeaturesUpToDate` runs as part of `check`.
- Adding a `WasmProposal` requires a `featureId` that exists in that snapshot. It also
  requires updating nothing in the webapp worker protocol — its allow-list is derived from
  `WasmProposal.entries` precisely so it cannot drift.

## Rules

- Keep all code platform-agnostic in `commonMain`. Do not add platform-specific source sets unless absolutely necessary.
- Do not add any UI framework dependencies (Compose, Jewel, IntelliJ Platform, HTML DOM).
- All production code uses the `org.jetbrains.hexana.shared` package prefix.
- When adding new shared logic, prefer pure functions over stateful classes.
- Both `idea-plugin` and `vscode-plugin:webview` maintain thin delegation wrappers for backward compatibility — update those when adding or changing public API here.

## Testing

- Run shared module tests: `./gradlew :plugins-shared:build`
- After changes, also run: `./gradlew :idea-plugin:test` and `./gradlew :vscode-plugin:webview:compileKotlinJs`
