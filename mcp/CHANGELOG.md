# Hexana MCP Changelog

## Unreleased

### Added
- The first published split CLI artifacts establish `hexana-cli` for `summarize-binary`, `summarize-module`, and
  `wasm-to-wat`, plus `hexana-cli-script` for `run-script`; both retain product `tools`, `version`, and `help`.
- Both CLI products are published as native `macos-arm64` and `linux-x64` packages with R8-obfuscated JDK 21 JVM
  fallback archives. A separate CLI downloads manifest and index describes these artifacts independently from MCP
  release artifacts.
- `inspect_binary` and the `hexana-wasm-tools` commands `validate-and-explain` and `metadata-audit` report component
  canonical definitions, start functions and values that cannot be decoded.
- Each public CLI product now ships its own README and a generated third-party notice covering the combined runtime
  dependencies of the public MCP server, `hexana-cli`, and `hexana-cli-script` distributions.
- `disassemble_function` and `get_instructions_for_functions` decode the wide-arithmetic instructions `i64.add128`,
  `i64.sub128`, `i64.mul_wide_s` and `i64.mul_wide_u`.

### Changed
- `get_function_call_graph` memory writes report `memoryOffset` as a 64-bit number and add `memoryIndex` for a non-zero
  memory. `query_artifacts` trace records carry `memoryIndex` too.
- The third-party notice shipped in every MCP and CLI bundle now also lists the Rust crates of the embedded Wasm modules and the upstream NOTICE and licence texts, and the native bundles name the GraalVM Community runtime they embed.
- `hexana-mcp` logs through `slf4j-simple` instead of logback (stderr only, as before). A logged exception now prints its stack trace on stderr, and log lines read `INFO message` instead of `INFO  hexana-mcp - message`.
- `hexana-mcp` is now MCP-only and exposes exactly `stdio`, `http`, `doctor`, `version`, and `help`. Direct
  `summarize-binary`, `summarize-module`, `wasm-to-wat`, `run-script`, and `tools` commands remain available only from
  their split CLI products where applicable; MCP protocol tools, including `run_binary_script`, are unchanged.
- The standalone MCP runtime and R8 package no longer include split CLI implementation or Wasm-printer dependencies.
- Standalone MCP profile names are now `default`, `advanced`, and `scripting`. The 29-tool default profile is the runtime and generated-registration default; the 18 advanced-only tools and the single scripting tool are disjoint. Legacy `production`, `full`, and `debug` aliases are rejected.
- Scripts see `implements` and `externalId` on a component's `binary.raw` imports and exports.
- MCP tool schemas now use schema version 3 and advertise bounded list inputs such as `indices.maxItems` for clients that validate requests before calling tools.

### Fixed
- Instruction text keeps the full 64-bit offset of memory64 loads and stores and shows their memory index when it is
  not 0.
- `list_memory` reports a 32-bit memory limit of 2^31 or more as an unsigned value instead of a negative number.
- Component tools now read imports and exports that carry name attributes, and `query_binary`,
  `list_component_surface` and the component compatibility tools report the full version when a name has a version
  suffix.
- Crash resolution and the SARIF output of `hexana-cli-script` report source locations for DWARF 5 modules that keep
  file names in `.debug_str`, such as the output of `wasm-tools parse --generate-dwarf lines`.
- Component values that are imported, exported or declared in a type are now also decoded in the form `wasm-tools`
  writes, when their type is a primitive or has type index 2 or more. The `externDescription` text and the generated
  component WAT show a value that equals another value as `eq`, not as a type.

## 0.4.0 - 2026-07-06

### Added
- Claude Desktop MCPB packaging can build platform-specific `hexana-core-<platform>.mcpb` bundles with the native Hexana MCP runtime, generated tool metadata, local validation, and smoke checks.
- Standalone MCP resource limits can be configured with CLI flags or environment variables, and oversized inputs now return deterministic resource-limit errors.
- MCP downloads publication now produces a root `releases.json` index for latest-version discovery in addition to the versioned release manifest.
- Split CLI launchers are packaged as `hexana-cli` for `summarize-binary`, `summarize-module`, and `wasm-to-wat`, plus `hexana-cli-script` for `run-script`; both use the shared MCP version, `tools`, `version`, `help`, and `HEXANA_CLI_*` resource, allowed-root, and telemetry environment variables.

### Changed
- The standalone MCP CLI accepts repeated `--allowed-root` arguments so MCPB directory-picker selections can be forwarded directly to the server.

## 0.3.1 - 2026-07-02

### Fixed
- Public Claude Code and Codex marketplace metadata now bundles the macOS arm64 and Linux x64 native MCP executables so marketplace installs use the native launcher on supported platforms.
- Release validation now rejects mismatched bundled-native marketplace metadata before public publication.
- Packaged Claude Code and Codex skill guidance now references only MCP tools available in the default release profile.

## 0.3.0 - 2026-07-01

### Added
- Binary inspection tools can summarize Wasm and native binaries, query binary records, and list or search functions.
- Native MCP release artifacts cover macOS arm64 and Linux x64, with Claude Code and Codex plugin wrappers preferring the bundled native executable on those platforms.

### Changed
- Standalone MCP release metadata now targets version 0.3.0 for the current server line.
- Windows users continue to use the JVM fallback package while native Windows binaries remain disabled for this release.

## 0.2.0 - 2026-06-23

### Added
- Native MCP release artifacts for macOS arm64 and Linux x64 are part of the release flow.
- Claude Code and Codex plugin ZIPs use bundled native executables on supported platforms and keep the JVM runtime as fallback.
- Release automation validates native artifact policy before publishing GitHub Release assets and public marketplace metadata.

### Changed
- Codex and Claude release automation is native-first by default: release publishing expects the native matrix ZIPs to be available before public publication.
