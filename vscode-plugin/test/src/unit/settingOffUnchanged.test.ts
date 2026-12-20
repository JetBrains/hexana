import * as fs from 'fs';
import * as path from 'path';
import {expect} from 'chai';
import {
    BUILTIN_LOAD_WASM_KEYS,
    builtinLoader,
    clearLsModuleCache,
    FakeWebview,
    fileUri,
    LanguageServerHost,
    routerModule,
    settle,
    UriLike,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

/** `vscode-plugin/`: the first directory up from here whose package.json is the Hexana extension. */
function extensionDir(): string {
    for (let dir = __dirname; ; dir = path.dirname(dir)) {
        const candidate = path.join(dir, 'package.json');
        if (fs.existsSync(candidate) && JSON.parse(fs.readFileSync(candidate, 'utf8')).name === 'hexana-wasm') {
            return dir;
        }
        if (path.dirname(dir) === dir) {
            throw new Error('vscode-plugin/package.json not found');
        }
    }
}

/**
 * With `hexana.languageServer.enabled` off, which is the default, nothing about opening a file may change: no client,
 * no process, no output channel, and the same `load-wasm` payload as before (no `languageServerFallback`).
 */
describe('language server setting off', function () {
    let vscode: VscodeMock;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    function offRouter(enabled: boolean, calls: Array<{ uri: UriLike; fallback?: { reason: string } }>, hostCreations: number[]) {
        return routerModule().createEditorRouter({
            isEnabled: () => enabled,
            createHost: (): LanguageServerHost => {
                hostCreations.push(1);
                throw new Error('createHost must not be called');
            },
            loadBuiltin: builtinLoader(calls),
        });
    }

    it('creates no client and opens through the current path without a fallback', async function () {
        const calls: Array<{ uri: UriLike; fallback?: { reason: string } }> = [];
        const hostCreations: number[] = [];
        const router = offRouter(false, calls, hostCreations);
        const panel = {webview: new FakeWebview()};

        const outcome = await router.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await settle();

        expect(outcome.mode).to.equal('builtin');
        expect(hostCreations).to.have.length(0);
        expect(calls).to.have.length(1);
        expect(calls[0].fallback, 'the loader must be called without a fallback').to.equal(undefined);
        expect(panel.webview.types()).to.deep.equal(['load-wasm']);
        expect(vscode.outputChannels.size, 'no output channel is created').to.equal(0);
        expect(vscode.warnings).to.deep.equal([]);
    });

    it('posts a load-wasm with exactly the payload keys it had before, and no languageServerFallback', async function () {
        const calls: Array<{ uri: UriLike; fallback?: { reason: string } }> = [];
        const router = offRouter(false, calls, []);
        const panel = {webview: new FakeWebview()};

        await router.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');

        const message = panel.webview.ofType('load-wasm')[0];
        expect(Object.keys(message)).to.have.members(BUILTIN_LOAD_WASM_KEYS);
        expect(Object.keys(message)).to.not.include('languageServerFallback');
    });

    it('leaves the webview protocol to the provider: remote and range messages are not consumed', async function () {
        const router = offRouter(false, [], []);
        const panel = {webview: new FakeWebview()};
        await router.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');

        expect(await router.handleMessage(panel, {type: 'read-byte-range', requestId: 'r', offset: 0, length: 16})).to.equal(false);
        expect(await router.handleMessage(panel, {type: 'search-bytes', requestId: 's', pattern: [1], from: 0, reverse: false}))
            .to.equal(false);
        expect(await router.handleMessage(panel, {type: 'tab-selected', tabName: 'Exports'})).to.equal(false);
        expect(panel.webview.posted).to.have.length(1);
    });

    it('keeps files the server never serves on the current path, without a badge, even with the setting on', async function () {
        const targets = [
            fileUri('/work/module.wasm.gz'),
            {scheme: 'hexana-module', fsPath: '/child.wasm', path: '/child.wasm', query: 'parent=x&entry=y', toString: () => 'hexana-module:/child.wasm'},
            {scheme: 'vscode-remote', fsPath: '/work/app.elf', path: '/work/app.elf', query: '', toString: () => 'vscode-remote:/work/app.elf'},
        ];

        for (const uri of targets) {
            const calls: Array<{ uri: UriLike; fallback?: { reason: string } }> = [];
            const hostCreations: number[] = [];
            const panel = {webview: new FakeWebview()};

            const outcome = await offRouter(true, calls, hostCreations).openEditor(panel, uri, 'x');

            expect(outcome.mode, uri.scheme).to.equal('builtin');
            expect(hostCreations, `${uri.scheme}: no client for a file the server never serves`).to.have.length(0);
            expect(calls[0].fallback, `${uri.scheme}: nothing failed, so no badge`).to.equal(undefined);
            expect(Object.keys(panel.webview.ofType('load-wasm')[0])).to.have.members(BUILTIN_LOAD_WASM_KEYS);
        }
    });

    it('pins the payload keys the current provider posts for a plain file', function () {
        const source = fs.readFileSync(path.join(extensionDir(), 'src', 'WasmEditorProvider.ts'), 'utf8');
        const start = source.indexOf('const loadMsg: Record<string, unknown> = {');
        expect(start, 'the load-wasm literal moved: update BUILTIN_LOAD_WASM_KEYS and this lookup').to.be.greaterThan(-1);
        const end = source.indexOf('\n                };', start);
        const literal = source.substring(start, end);
        // `loadMsg.<key> = ...` at the block's own indentation is unconditional; deeper ones (decompressed,
        // parentFileName, canRunApk) only apply to some files and are not part of the plain-file payload.
        const afterLiteral = source.substring(end, source.indexOf('webviewPanel.webview.postMessage(loadMsg)', end));

        const keys = [
            ...[...literal.matchAll(/^\s+([A-Za-z]+):/gm)].map((match) => match[1]),
            ...[...afterLiteral.matchAll(/^ {16}loadMsg\.([A-Za-z]+) =/gm)].map((match) => match[1]),
        ];

        expect(keys).to.have.members(BUILTIN_LOAD_WASM_KEYS);
    });

    it('asks the webview for editor-timing messages only through a key that is not part of the plain-file payload', function () {
        // The webview's built-in path posts editor-timing only when load-wasm carries `editorTiming: true`. The host
        // sets it only with the language server setting on, so it is not one of the unconditional keys pinned above,
        // and with the setting off the webview posts no timing message.
        const source = fs.readFileSync(path.join(extensionDir(), 'src', 'WasmEditorProvider.ts'), 'utf8');
        expect(BUILTIN_LOAD_WASM_KEYS).to.not.include('editorTiming');
        const assignment = source.split('\n').find((line) => /loadMsg\.editorTiming\s*=/.test(line));
        expect(assignment, 'WasmEditorProvider sets loadMsg.editorTiming for the language server on case').to.not.equal(undefined);
        expect(/^ {20,}loadMsg\.editorTiming/.test(assignment!), `conditional, deeper than the plain-file keys: '${assignment}'`)
            .to.equal(true);
    });
});
