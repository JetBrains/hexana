import {expect} from 'chai';
import {
    builtinLoader,
    clearLsModuleCache,
    clientModule,
    FakeWebview,
    fallbackReasons,
    fileUri,
    Harness,
    logChannel,
    makeHarness,
    RemoteDocumentSession,
    routerModule,
    sessionModule,
    settle,
    totalStarts,
    UriLike,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

const MINUTE = 60_000;

/**
 * What happens to server-mode editors when the server process dies: a restart that keeps them (same tab ids), and the
 * terminal state after three closes within three minutes, which only the restart command leaves.
 */
describe('language server crash and restart', function () {
    let vscode: VscodeMock;
    let harness: Harness;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
        harness = makeHarness();
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    interface Editor {
        webview: FakeWebview;
        session: RemoteDocumentSession;
    }

    async function openEditor(name: string): Promise<Editor> {
        const webview = new FakeWebview();
        const session = sessionModule().createRemoteDocumentSession({
            host: harness.host,
            webview,
            uri: fileUri(`/work/${name}`),
            fileName: name,
        });
        const outcome = await session.open();
        expect(outcome).to.deep.equal({kind: 'serving'});
        await settle();
        return {webview, session};
    }

    async function crash(): Promise<void> {
        harness.client().crash();
        await settle(10);
    }

    const stopped = (editor: Editor): boolean[] =>
        editor.webview.ofType('remote-server-stopped').map((message) => message.final as boolean);

    describe('a single crash', function () {
        it('tells every editor the server stopped, restarts it and reopens each file', async function () {
            const a = await openEditor('a.elf');
            const b = await openEditor('b.elf');

            await crash();

            for (const editor of [a, b]) {
                expect(stopped(editor)).to.deep.equal([false]);
                expect(editor.webview.ofType('load-remote'), 'reopened').to.have.length(2);
                const types = editor.webview.types();
                expect(types.lastIndexOf('load-remote')).to.be.greaterThan(types.indexOf('remote-server-stopped'));
            }
            expect(totalStarts(harness)).to.equal(2);
            expect(harness.host.isRunning).to.equal(true);
            expect(a.webview.ofType('load-remote')[1].filePath).to.equal('/work/a.elf');
            expect(b.webview.ofType('load-remote')[1].filePath).to.equal('/work/b.elf');
        });

        it('shows no warning for a crash that restarts', async function () {
            await openEditor('a.elf');

            await crash();

            expect(vscode.warnings).to.deep.equal([]);
        });

        it('keeps the tab ids: the reopened document answers the same placeholder under a new document id', async function () {
            const editor = await openEditor('a.elf');
            await editor.session.handleMessage({
                type: 'remote-request', requestId: 'before', method: 'hexana/tab', params: {placeholderId: '0:Symbols'},
            });
            await settle();
            expect(editor.webview.ofType('remote-response')[0].result.tabs[0].id).to.equal('0:Symbols');

            await crash();
            await editor.session.handleMessage({
                type: 'remote-request', requestId: 'after', method: 'hexana/tab', params: {placeholderId: '0:Symbols'},
            });
            await settle();

            const after = editor.webview.ofType('remote-response').find((reply) => reply.requestId === 'after')!;
            expect(after.error).to.equal(undefined);
            expect(after.result.tabs[0].id).to.equal('0:Symbols');
            expect(harness.server.openDocIds()).to.deep.equal([harness.server.requestsFor('hexana/tab').pop().docId]);
        });

        it('answers a request that was in flight when the server died exactly once', async function () {
            const editor = await openEditor('a.elf');
            harness.server.hold('hexana/tab');
            await editor.session.handleMessage({
                type: 'remote-request', requestId: 'inflight', method: 'hexana/tab', params: {placeholderId: '0:Symbols'},
            });
            await settle();

            await crash();

            const replies = editor.webview.ofType('remote-response').filter((reply) => reply.requestId === 'inflight');
            expect(replies).to.have.length(1);
        });

        it('does not reopen an editor that was disposed before the crash', async function () {
            const kept = await openEditor('a.elf');
            const gone = await openEditor('b.elf');
            await gone.session.dispose();
            const posted = gone.webview.posted.length;

            await crash();

            expect(gone.webview.posted.length).to.equal(posted);
            expect(kept.webview.ofType('load-remote')).to.have.length(2);
        });

        it('lets a session be disposed after the server forgot its document', async function () {
            const editor = await openEditor('a.elf');
            harness.client().server.reset();

            await editor.session.dispose();
        });
    });

    describe('three closes within three minutes', function () {
        /** Three crashes ten seconds apart. [editors] is only here to read as what the loop acts on. */
        async function crashLoop(_editors: Editor[], expectTerminal = true): Promise<void> {
            await crash();
            harness.clock.now += 10_000;
            await crash();
            harness.clock.now += 10_000;
            await crash();
            if (expectTerminal) {
                expect(harness.host.state, 'after the third close').to.equal('terminal');
            }
        }

        it('sends final:true to every server-mode editor and stops restarting', async function () {
            const a = await openEditor('a.elf');
            const b = await openEditor('b.elf');

            await crashLoop([a, b]);

            for (const editor of [a, b]) {
                expect(stopped(editor)).to.deep.equal([false, false, true]);
                expect(editor.webview.types().pop(), 'no reopen after the final stop').to.equal('remote-server-stopped');
            }
            expect(totalStarts(harness), 'initial start and two restarts').to.equal(3);
            expect(harness.host.isRunning).to.equal(false);
        });

        it('shows one warning with the crash-loop text and Show Log / Restart', async function () {
            await openEditor('a.elf');
            await openEditor('b.elf');

            await crashLoop([]);
            await settle();

            expect(vscode.warnings).to.deep.equal([{
                message: 'The Hexana language server stopped after repeated crashes. New files open in the built-in viewer.',
                buttons: ['Show Log', 'Restart'],
            }]);
            expect(fallbackReasons().CRASH_LOOP_WARNING).to.equal(vscode.warnings[0].message);
        });

        it('lets new opens take the current path, with a fallback badge, until a restart', async function () {
            await openEditor('a.elf');
            await crashLoop([]);
            const calls: Array<{ uri: UriLike; fallback?: { reason: string } }> = [];
            const router = routerModule().createEditorRouter({
                isEnabled: () => true,
                createHost: () => harness.host,
                loadBuiltin: builtinLoader(calls),
            });
            const panel = {webview: new FakeWebview()};
            const startsBefore = totalStarts(harness);

            const outcome = await router.openEditor(panel, fileUri('/work/new.elf'), 'new.elf');
            await settle();

            expect(outcome.mode).to.equal('builtin');
            expect(calls[0].fallback!.reason).to.match(/^The Hexana language server is unavailable: .*repeated crashes\.$/);
            expect(panel.webview.ofType('load-wasm')).to.have.length(1);
            expect(totalStarts(harness), 'no attempt to start it again').to.equal(startsBefore);
            expect(vscode.warnings, 'the crash-loop warning is not repeated').to.have.length(1);
        });

        it('reports a crash reason from ensureServer', async function () {
            await openEditor('a.elf');
            await crashLoop([]);

            const outcome = await harness.host.ensureServer();

            expect(outcome.ok).to.equal(false);
            expect((outcome as { reason: string }).reason).to.match(/repeated crashes/);
        });

        it('does not count crashes that are further apart than three minutes', async function () {
            await openEditor('a.elf');

            await crash();
            harness.clock.now += 2 * MINUTE;
            await crash();
            harness.clock.now += 2 * MINUTE;
            await crash();
            harness.clock.now += 2 * MINUTE;
            await crash();

            expect(harness.host.state).to.equal('running');
            expect(totalStarts(harness)).to.equal(5);
            expect(vscode.warnings).to.deep.equal([]);
        });

        it('runs the restart command from the warning\'s Restart button', async function () {
            clientModule().registerRestartCommand(harness.host);
            await openEditor('a.elf');
            vscode.warningActions.push('Restart');

            await crashLoop([], false);
            await settle(10);

            expect(vscode.executedCommands.map((entry) => entry.name)).to.include('hexana.languageServer.restart');
            expect(harness.host.isRunning).to.equal(true);
        });

        it('reveals the log from the warning\'s Show Log button', async function () {
            await openEditor('a.elf');
            vscode.warningActions.push('Show Log');

            await crashLoop([]);
            await settle();

            expect(logChannel(vscode)!.shown).to.be.greaterThan(0);
        });

    });

    describe('the restart command', function () {
        it('is registered as hexana.languageServer.restart', function () {
            const {registerRestartCommand, RESTART_COMMAND} = clientModule();

            registerRestartCommand(harness.host);

            expect(RESTART_COMMAND).to.equal('hexana.languageServer.restart');
            expect(vscode.commands.has('hexana.languageServer.restart')).to.equal(true);
        });

        it('reopens editors that are in the terminal state', async function () {
            clientModule().registerRestartCommand(harness.host);
            const a = await openEditor('a.elf');
            const b = await openEditor('b.elf');
            await crash();
            harness.clock.now += 10_000;
            await crash();
            harness.clock.now += 10_000;
            await crash();
            expect(stopped(a).pop()).to.equal(true);

            await (vscode.module as any).commands.executeCommand('hexana.languageServer.restart');
            await settle(10);

            for (const editor of [a, b]) {
                expect(stopped(editor), 'terminal, then restarting').to.deep.equal([false, false, true, false]);
                expect(editor.webview.types().pop()).to.equal('load-remote');
            }
            expect(harness.host.state).to.equal('running');
            expect(await harness.host.ensureServer()).to.deep.equal({ok: true});
        });

        it('serves new opens through the server again after a crash loop', async function () {
            clientModule().registerRestartCommand(harness.host);
            await openEditor('a.elf');
            await crash();
            harness.clock.now += 10_000;
            await crash();
            harness.clock.now += 10_000;
            await crash();

            await (vscode.module as any).commands.executeCommand('hexana.languageServer.restart');
            await settle(10);

            const fresh = await openEditor('fresh.elf');
            expect(fresh.webview.ofType('load-remote')).to.have.length(1);
        });

        it('starts crash counting afresh', async function () {
            clientModule().registerRestartCommand(harness.host);
            await openEditor('a.elf');
            await crash();
            harness.clock.now += 10_000;
            await crash();
            harness.clock.now += 10_000;
            await crash();
            await (vscode.module as any).commands.executeCommand('hexana.languageServer.restart');
            await settle(10);

            await crash();

            expect(harness.host.state, 'one crash after a restart restarts again').to.equal('running');
        });

        it('takes a healthy server through "restarting" for every editor', async function () {
            clientModule().registerRestartCommand(harness.host);
            const a = await openEditor('a.elf');
            const b = await openEditor('b.elf');
            const starts = totalStarts(harness);

            await (vscode.module as any).commands.executeCommand('hexana.languageServer.restart');
            await settle(10);

            for (const editor of [a, b]) {
                expect(stopped(editor)).to.deep.equal([false]);
                expect(editor.webview.ofType('load-remote')).to.have.length(2);
            }
            expect(totalStarts(harness)).to.be.greaterThan(starts);
            expect(vscode.warnings).to.deep.equal([]);
        });
    });
});
