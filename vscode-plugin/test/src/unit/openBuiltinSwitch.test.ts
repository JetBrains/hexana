import {expect} from 'chai';
import {
    BUILTIN_LOAD_WASM_KEYS,
    builtinLoader,
    clearLsModuleCache,
    fallbackReasons,
    FakeWebview,
    fileUri,
    Harness,
    makeHarness,
    routerModule,
    settle,
    UriLike,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

const ON_REQUEST = 'Opened in the built-in viewer on request. Reopen the file to use the language server.';

/**
 * "Open in Built-in Viewer" in the editor: the session closes and the same webview gets the usual `load-wasm`,
 * badged as chosen by the user. It happens only on request, never by itself.
 */
describe('switching an editor to the built-in viewer', function () {
    let vscode: VscodeMock;
    let harness: Harness;
    let calls: Array<{ uri: UriLike; fallback?: { reason: string } }>;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
        harness = makeHarness();
        calls = [];
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    function router() {
        return routerModule().createEditorRouter({
            isEnabled: () => true,
            createHost: () => harness.host,
            loadBuiltin: builtinLoader(calls),
        });
    }

    it('closes the session and posts load-wasm with the usual keys plus languageServerFallback to the same webview', async function () {
        const subject = router();
        const panel = {webview: new FakeWebview()};
        await subject.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await settle();
        expect(panel.webview.ofType('load-remote')).to.have.length(1);

        const consumed = await subject.handleMessage(panel, {type: 'remote-open-builtin'});
        await settle();

        expect(consumed).to.equal(true);
        expect(harness.server.closedDocIds).to.deep.equal(['d1']);
        const loads = panel.webview.ofType('load-wasm');
        expect(loads).to.have.length(1);
        expect(Object.keys(loads[0])).to.have.members([...BUILTIN_LOAD_WASM_KEYS, 'languageServerFallback']);
        expect(loads[0].languageServerFallback).to.deep.equal({reason: ON_REQUEST});
        expect(loads[0].filePath).to.equal('/work/app.elf');
        expect(calls).to.have.length(1);
        expect(calls[0].uri.fsPath).to.equal('/work/app.elf');
    });

    it('uses the same wording as the badge tooltip', function () {
        expect(fallbackReasons().ON_REQUEST_TOOLTIP).to.equal(ON_REQUEST);
    });

    it('stops relaying that editor, leaves the built-in handlers to the provider', async function () {
        const subject = router();
        const panel = {webview: new FakeWebview()};
        await subject.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await subject.handleMessage(panel, {type: 'remote-open-builtin'});
        await settle();
        const reads = harness.server.requestsFor('hexana/readRange').length;

        const consumed = await subject.handleMessage(panel, {type: 'read-byte-range', requestId: 'r', offset: 0, length: 16});
        await settle();

        expect(consumed).to.equal(false);
        expect(harness.server.requestsFor('hexana/readRange')).to.have.length(reads);
        expect(panel.webview.ofType('byte-range-content')).to.have.length(0);
    });

    it('keeps the server and the other editors running', async function () {
        const subject = router();
        const switched = {webview: new FakeWebview()};
        const other = {webview: new FakeWebview()};
        await subject.openEditor(switched, fileUri('/work/a.elf'), 'a.elf');
        await subject.openEditor(other, fileUri('/work/b.elf'), 'b.elf');

        await subject.handleMessage(switched, {type: 'remote-open-builtin'});
        await settle();
        const consumed = await subject.handleMessage(other, {type: 'read-byte-range', requestId: 'r', offset: 0, length: 4});
        await settle();

        expect(harness.clients).to.have.length(1);
        expect(harness.clients[0].stopCalls).to.equal(0);
        expect(consumed).to.equal(true);
        expect(other.webview.ofType('byte-range-content')).to.have.length(1);
        expect(other.webview.ofType('byte-range-content')[0].error).to.equal(undefined);
        expect(harness.server.openDocIds()).to.deep.equal(['d2']);
    });

    it('does not close the document twice when the panel is disposed afterwards', async function () {
        const subject = router();
        const panel = {webview: new FakeWebview()};
        await subject.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await subject.handleMessage(panel, {type: 'remote-open-builtin'});
        await settle();

        await subject.closeEditor(panel);
        await settle();

        expect(harness.server.requestsFor('hexana/close')).to.have.length(1);
    });

    it('works from the open-failed state, where there is no document to close', async function () {
        harness.server.failNext('hexana/open', 'ioError', 'Permission denied');
        const subject = router();
        const panel = {webview: new FakeWebview()};

        const opened = await subject.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await settle();
        expect(opened.mode).to.equal('server');
        expect(panel.webview.ofType('remote-open-failed')).to.have.length(1);

        await subject.handleMessage(panel, {type: 'remote-open-builtin'});
        await settle();

        expect(harness.server.requestsFor('hexana/close')).to.have.length(0);
        expect(panel.webview.ofType('load-wasm')).to.have.length(1);
        expect(panel.webview.ofType('load-wasm')[0].languageServerFallback).to.deep.equal({reason: ON_REQUEST});
    });

    it('ignores remote-open-builtin from an editor that is not in server mode', async function () {
        harness.java.result = {kind: 'notFound'};
        const subject = router();
        const panel = {webview: new FakeWebview()};
        await subject.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
        await settle();
        const loads = calls.length;

        const consumed = await subject.handleMessage(panel, {type: 'remote-open-builtin'});
        await settle();

        expect(consumed).to.equal(false);
        expect(calls).to.have.length(loads);
    });
});
