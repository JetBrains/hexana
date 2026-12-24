# Component Model encoding fixtures

Small components that cover component-model encodings the parser decodes: canonical definitions, core
type section entries and component values (Binary.md at commit `96da1d4f5298b57394119b0c09e1e995d97a3687`).

| Fixture | Source | Feature flags |
|---|---|---|
| `canon-all.wasm` | `canon-all.wat` | none |
| `core-types.wasm` | `core-types.wat` | none |
| `value-bounds.wasm` | `value-bounds.wat` | none for `parse`; `validate` needs `--features all` |

Generated with `wasm-tools 1.245.1` (`~/.cargo/bin/wasm-tools`). No `--features` flags were needed:
`wasm-tools parse` encodes the async (🔀), error-context (📝) and `thread.index` /
`thread.new-indirect` (🧵) built-ins without validating them.

```sh
wasm-tools parse canon-all.wat  -o canon-all.wasm
wasm-tools parse core-types.wat -o core-types.wasm
wasm-tools parse value-bounds.wat -o value-bounds.wasm
```

Entry offsets asserted in the tests come from `wasm-tools dump <file>.wasm`.

`value-bounds.wasm` has component values in the form `wasm-tools` writes: `0x02 <valtype>`, without the
`valuebound` byte that Binary.md puts between them. The first three types keep the imported value away from
type index 0 and 1, which cannot be told apart from a `valuebound`.

Not covered by these fixtures (wasm-tools 1.245.1 cannot emit them, or they are newer / legacy
encodings), and tested with hand-written bytes in
`wasmParser/src/commonTest/kotlin/org/jetbrains/hexana/wasm/components/CanonSectionTest.kt`:

- `0x28..0x2d` thread built-ins: wasm-tools 1.245.1 still uses the older `thread.suspend-to` naming;
- `0x2e` / `0x2f` stream/future forward (➡️);
- `0x40..0x42` shared-everything threads (🧵②);
- legacy `0x07` (resource.drop async) and `0x08` (backpressure.set);
- the legacy `0x01` cancellable byte after `0x0c 0x20 0x21 0x29..0x2d`.

The specification form of a component value (`0x02 0x01 <valtype>`, `0x02 0x00 <valueidx>`) is tested with
hand-written bytes in `ComponentValueBoundTest.kt` in the same folder.
