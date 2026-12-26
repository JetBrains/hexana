# Changelog

All notable changes to the Hexana Webapp are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- The static package now includes `THIRD-PARTY-NOTICES.md`, listing the third-party components it contains with their licences.
- GGUF and safetensors model files open with "Header", "Metadata" (GGUF only) and "Tensors" tabs, recognized by content; scripts read them as `binary.raw.parsedGguf` / `binary.raw.parsedSafetensors`.
- Navigable nodes in the component "Dependencies" graph: double-clicking a core module or a nested component opens it in its own tab, and double-clicking an import or an export selects that entity's bytes in the hex view. The byte ranges travel with the graph the parser Worker already produces, so no reparse happens on the Window. Core and component instances stay inert — the parser records no per-entry offset for them.
- .NET assemblies: a ".NET" overview, "Types", "Methods", "Assembly Refs" and ".NET Metadata" tabs, an "IL Disassembly" view (one foldable section per type, with resolved call targets and `.try` clauses), and a "Top" breakdown of every section by what owns its bytes — ReadyToRun native code per method, ReadyToRun tables, IL bodies, metadata and resources.
- .NET `.resources` files open with "Header" and "Resources" tabs listing every entry with its decoded value; resource sets embedded in an assembly expand in its ".NET Metadata → Resources" tab. Scripts read the entries through `binary.raw.parsedResources`.
- PDB debug symbols open with their tabs: Windows PDBs ("PDB", "Streams", "Modules", "Source Files", "Section Contributions") and .NET Portable PDBs ("Portable PDB", "Documents", "Streams", "Tables"). The parser Worker reports them as `pdb` and `portable-pdb`.
- .NET assemblies with an embedded Portable PDB (`-debug:embedded`) show ILDasm-style `.line` directives in "IL Disassembly" and a "Source" column in "Methods".
- The wide-arithmetic instructions `i64.add128`, `i64.sub128`, `i64.mul_wide_s` and `i64.mul_wide_u` are decoded and shown in the "WAT (virtualized)" tab, and the proposal is detected.
- 64-bit memories and tables (memory64): the "WAT (virtualized)" tab shows memory offsets above 2^31, the memory index of loads and stores, and the `i64`, `shared` and page-size parts of memory and table limits.

### Fixed

- Component Model files whose imports or exports carry name attributes (such as a version suffix), or that build component instances from inline exports, no longer fail to parse, and those instances are read correctly in the "Dependencies" graph.
- Component values that are imported, exported or declared in a type are now also decoded in the form `wasm-tools` writes, when their type is a primitive or has type index 2 or more. A value that equals another value is shown as `eq`, not as a type.
- Android `resources.arsc`, Apache Parquet and Arrow files no longer fail with "Failed to parse the file in the Worker": the parser Worker produced a format the Window's protocol did not accept, and dropped the whole presentation.
- A 32-bit table or memory limit of 2^31 or more (such as an imported table with maximum `0xffffffff`) is shown unsigned in the "WAT (virtualized)" tab instead of as a negative number.
- The "Debug Info" tab shows source lines of ELF and Mach-O files whose DWARF 5 line tables keep file names in `.debug_str`.
- A component with an import or export that cannot be read now opens. Its tables leave out only that entry and the ones after it in the same section, and say so; the Problems tab names the offset.
- In the "Dependencies" graph, nested components after an import or alias that cannot be read could have a wrong number and wrong edges. They now have no number and no edges, and a line above the graph says so.

## [0.1.1] - 2026-08-28

### Changed

- Replaced the About popup with an accessible Release notes drawer that shows the bundled release history.
- Expanded custom scripts with a shared binary API and structured table output.

## [0.1.0] - 2026-08-14

### Added

- Initial public Webapp release.
