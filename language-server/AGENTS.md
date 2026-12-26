# language-server Module

Read the root `AGENTS.md` first, then this file.

## What This Module Contains

The Hexana language server: a JVM application (`org.jetbrains.hexana.lsp.MainKt --stdio`) that the VS Code extension
starts when `hexana.languageServer.enabled` is on. It maps the file the user opened, builds the provider with the
shared `createBinaryProvider`, and serves the webview through the extension host.

- `jsonrpc/`: LSP base-protocol framing (`LspFraming`, `LspFrameReader`) and `JsonRpcEndpoint` (serialized writer,
  request id to job, `$/cancelRequest`, exactly one reply per request).
- `HexanaLanguageServer`: lifecycle (`initialize` with `protocolVersion: 2`, `shutdown`, `exit`) and the `hexana/*`
  handlers: `open`, `close`, `readRange`, `search`, `structure`, `tabs`, `tab`, `tableRows`, plus the
  `hexana/documentChanged` notification.
- `DocumentSession`: one open document, its mapping generation, the per-document tab dispatcher (two at a time),
  memoized tab resolution and change detection.
- `SegmentFileBytes`: `LargeBytes` over one `MemorySegment` of a shared `Arena`; `close()` releases the mapping.
- `TestHooks`: test-only delays and faults (see below).

## Rules

- **Java 22 floor.** `FileChannel.map(mode, offset, size, arena)` is final in Java 22. The module compiles with
  `-Xjdk-release=22`; `encdec` stays Java 21 compatible, so the closeable mapping lives here.
- **stdout is protocol only.** Every log line goes to stderr. `main` redirects `System.out` to stderr so a stray
  `println` cannot corrupt a frame.
- **No analysis code here.** Tabs, structure ranges, coverage and format labels come from `binaryProvider` and
  `plugins-shared` (`TableTabsProviderRegistry`, `TableWire`, `orderTableTabs`). A new tab added to a
  `TableTabsProvider` appears through the server without a change in this module.
- **`hexana/open` does not parse.** It maps the file and resolves the provider kind. For Wasm, component, Parquet
  and Arrow files the provider is built once per mapping generation by the first structure or tab request. Every
  other kind is cheap to construct: open builds it through `ServerConfig.providerFactory` for the format label and
  keeps it as the generation's provider, so a session still builds one provider.
- **Watcher events leave the reader thread.** `workspace/didChangeWatchedFiles` is handled on `Dispatchers.IO`:
  releasing a mapping can wait for readers of its arena, and the reader thread must keep serving other requests.
- **Shared computations.** A memoized tab or `groupedTabs` computation is cancelled only when its last waiting
  request is; cancelling one request never fails another that waits for the same result.
- **Mapping lifecycle.** A changed, truncated or deleted file releases its mapping and answers `fileChanged` /
  `fileGone` from then on. Idle release (on by default on Windows) happens only with no request or computation in
  flight; it never makes a reader wait. `hexana/close` releases at once; a computation that touches the mapping
  afterwards gets `IllegalStateException`, not a crash. A truncation fault (`InternalError`) becomes `fileChanged`.
- **Orphans exit.** The server stops on end of stdin and when the `initialize` `processId` dies.
- Unknown notifications are ignored without a reply; unknown requests get -32601.

## Test Hooks

`HEXANA_LSP_TEST_HOOKS` is read once at start. Unset, no hook code runs. Format, `;`-separated, seven keys:

- `delayOpenMs=<n>`;
- `delayTab=<name>:<ms>` and `failTab=<name>`: a named (`table` or `group`) placeholder only;
- `delayProviderTabs=<ms>` and `failProviderTabs`: every `provider` placeholder (native formats);
- `failTableRows=<title>`: the resolved tab with this title;
- `failStructure`: the parse gate fails with the message `test hook`; tabs keep resolving.

A failure hook throws inside the computation, so it takes the same error path as a real fault. This is a documented
test-only surface for the VS Code UI checks, which cannot inject providers. The `stat` bypass of the truncation test
is the constructor parameter `ServerConfig.checkFileOnEachRequest`, not a hook.

## Placeholders

`hexana/tabs` lists placeholders; `hexana/tab` resolves one. Kinds: `table` and `group` (`"<i>:<name>"`, one per
name the provider's probe `availableTabNames` advertises), `provider` (`"<i>:*"`, a provider without a probe: all its
tabs) and `remainder` (`"<i>:+"`, one per provider with a probe, priority `High`, `indexInProvider` `-1`, hidden by
the client).

The remainder resolves to the `tableTabs` and `groupedTabs` entries the probe did not advertise, so a tab a probe
leaves out still appears (a Wasm module without tags whose code has an exception surface gets `Exceptions` this
way). Usually it resolves to nothing. Each entry keeps its in-process place: the ordinary and grouped lists form one
index space (grouped probe name `g` has index `ordinary.size + g`); an entry takes the index of the nearest
advertised name before it in `tableTabs` followed by `groupedTabs` (`-1` if none) and a `subIndex` from 1 after
that name. The sort key is `(priority, providerIndex, indexInProvider, subIndex)`.

Cost: the remainder repeats part of the work. It runs the provider's full `tableTabs` once more after the visible
tabs resolved one by one, and `groupedTabs` (shared with the group placeholders through the per-session memo). It
runs in the per-document tab dispatcher like any tab. A throwing `tableTabs` fails only the remainder (`tabFailed`).

## Parse gate

`hexana/structure` is the session's parse gate (one memoized computation). A failure answers `parseFailed`. Tab-side
requests (`tabs`, `tab`, `tableRows`) do not wait for it when they succeed; when they throw, they answer `parseFailed`
with the gate's message if the gate failed, else `tabFailed`. Only a new `hexana/structure` recomputes a failed gate.
`hexana/open` returns `format.structureTab`, true for core Wasm and component files only (a kind check, no parse).

## Testing

- `./gradlew :language-server:test`
- Tests that touch the 3 GiB sparse fixture need a file system with sparse files.
