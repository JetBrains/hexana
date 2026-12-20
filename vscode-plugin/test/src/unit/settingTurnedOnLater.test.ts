import {expect} from 'chai';
import {
    BUILTIN_LOAD_WASM_KEYS,
    builtinLoader,
    clearLsModuleCache,
    FakeWebview,
    fileUri,
    Harness,
    makeHarness,
    routerModule,
    settle,
    UriLike,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

/**
 * Editors that were already open when the user turns the setting on keep their path and carry no badge. The
 * `Built-in viewer` badge means "setting on, server not used for this file"; on an editor opened while the setting
 * was off it would read as a failure. The badge is driven only by `languageServerFallback` in `load-wasm`.
 */
describe('turning the setting on with editors already open', function () {
    let vscode: VscodeMock;
    let harness: Harness;
    let calls: Array<{ uri: UriLike; fallback?: { reason: string } }>;
    let enabled: boolean;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
        harness = makeHarness();
        calls = [];
        enabled = false;
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    function router() {
        return routerModule().createEditorRouter({
            isEnabled: () => enabled,
            createHost: () => harness.host,
            loadBuiltin: builtinLoader(calls),
        });
    }

    it('an editor opened with the setting off gets load-wasm without languageServerFallback', async function () {
        const subject = router();
        const panel = {webview: new FakeWebview()};

        const opened = await subject.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await settle();

        expect(opened.mode).to.equal('builtin');
        const loads = panel.webview.ofType('load-wasm');
        expect(loads).to.have.length(1);
        expect(Object.keys(loads[0])).to.have.members([...BUILTIN_LOAD_WASM_KEYS]);
        expect(loads[0]).to.not.have.property('languageServerFallback');
        expect(calls).to.have.length(1);
        expect(calls[0].fallback).to.equal(undefined);
    });

    it('after the switch, the old editor gets no new load-wasm, no badge and no server traffic', async function () {
        const subject = router();
        const old = {webview: new FakeWebview()};
        await subject.openEditor(old, fileUri('/work/old.elf'), 'old.elf');
        await settle();

        enabled = true;
        const consumed = await subject.handleMessage(old, {type: 'read-byte-range', requestId: 'r', offset: 0, length: 16});
        const builtinSwitch = await subject.handleMessage(old, {type: 'remote-open-builtin'});
        await settle();

        expect(consumed, 'the old editor keeps the built-in handlers').to.equal(false);
        expect(builtinSwitch, 'the old editor is not a server-mode editor').to.equal(false);
        expect(old.webview.ofType('load-wasm')).to.have.length(1);
        expect(old.webview.ofType('load-wasm')[0]).to.not.have.property('languageServerFallback');
        expect(old.webview.ofType('load-remote')).to.have.length(0);
        expect(old.webview.ofType('remote-status')).to.have.length(0);
        expect(harness.clients, 'turning the setting on starts nothing by itself').to.have.length(0);
    });

    it('a file opened after the switch uses the server, the old editor is still unbadged', async function () {
        const subject = router();
        const old = {webview: new FakeWebview()};
        await subject.openEditor(old, fileUri('/work/old.elf'), 'old.elf');
        await settle();

        enabled = true;
        const fresh = {webview: new FakeWebview()};
        const opened = await subject.openEditor(fresh, fileUri('/work/new.elf'), 'new.elf');
        await settle();

        expect(opened.mode).to.equal('server');
        expect(fresh.webview.ofType('load-remote')).to.have.length(1);
        expect(old.webview.ofType('load-wasm')).to.have.length(1);
        expect(old.webview.ofType('load-wasm')[0]).to.not.have.property('languageServerFallback');
        expect(calls.filter((call) => call.fallback !== undefined)).to.have.length(0);
    });
});
