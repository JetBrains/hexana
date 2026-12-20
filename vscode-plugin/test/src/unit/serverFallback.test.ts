import {expect} from 'chai';
import {
    builtinLoader,
    clearLsModuleCache,
    FakeClientScript,
    FakeWebview,
    fileUri,
    Harness,
    logChannel,
    makeHarness,
    routerModule,
    settle,
    UriLike,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

const BUTTONS = ['Open Settings', 'Show Log', 'Turn Off'];
const NO_JAVA = 'no Java runtime found (set hexana.languageServer.javaHome or JAVA_HOME)';

interface Case {
    name: string;
    reason: string;
    script?: FakeClientScript;
    initializeTimeoutMs?: number;
    setup?(harness: Harness): void;
    /** The server must not even be spawned. */
    neverSpawned?: boolean;
}

const CASES: Case[] = [
    {
        name: 'no Java',
        reason: NO_JAVA,
        setup: (h) => { h.java.result = {kind: 'notFound'}; },
        neverSpawned: true,
    },
    {
        name: 'Java 21',
        reason: 'Java 21 found at /usr/lib/jvm/java-21/bin/java, Java 22 or later is required',
        setup: (h) => { h.java.result = {kind: 'tooOld', path: '/usr/lib/jvm/java-21/bin/java', version: 21}; },
        neverSpawned: true,
    },
    {
        name: 'an invalid javaHome',
        reason: 'hexana.languageServer.javaHome does not contain bin/java',
        setup: (h) => { h.java.result = {kind: 'invalidJavaHome', path: '/empty'}; },
        neverSpawned: true,
    },
    {
        name: 'missing server/lib',
        reason: 'the server files are missing from this installation; reinstall the extension',
        setup: (h) => { h.files.present = false; },
        neverSpawned: true,
    },
    {
        name: 'an exit during initialize',
        reason: 'the server exited during start-up (exit code 1)',
        script: {startBehavior: 'exit', exitCode: 1},
    },
    {
        name: 'an initialize timeout',
        reason: 'the server did not respond within 20 seconds',
        script: {startBehavior: 'hang'},
        initializeTimeoutMs: 30,
    },
    {
        name: 'a protocol mismatch',
        reason: 'the server version does not match the extension; reinstall the extension',
        script: {startBehavior: 'protocolMismatch'},
    },
];

describe('language server fallback', function () {
    let vscode: VscodeMock;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    function harnessFor(testCase: Case): Harness {
        const harness = makeHarness({script: testCase.script, initializeTimeoutMs: testCase.initializeTimeoutMs});
        testCase.setup?.(harness);
        return harness;
    }

    function routerFor(harness: Harness, calls: Array<{ uri: UriLike; fallback?: { reason: string } }>) {
        return routerModule().createEditorRouter({
            isEnabled: () => true,
            createHost: () => harness.host,
            loadBuiltin: builtinLoader(calls),
        });
    }

    describe('the controller', function () {
        for (const testCase of CASES) {
            it(`falls back on ${testCase.name} and warns once`, async function () {
                const harness = harnessFor(testCase);

                const first = await harness.host.ensureServer();
                await settle();
                const second = await harness.host.ensureServer();
                await settle();

                expect(first).to.deep.equal({ok: false, reason: testCase.reason});
                expect(second).to.deep.equal({ok: false, reason: testCase.reason});
                expect(vscode.warnings).to.deep.equal([{
                    message: `Hexana language server is unavailable: ${testCase.reason}. Files open in the built-in viewer.`,
                    buttons: BUTTONS,
                }]);
                if (testCase.neverSpawned) {
                    expect(harness.clients, 'no process may be spawned').to.have.length(0);
                }
                expect(harness.host.isRunning).to.equal(false);
            });
        }

        it('does not warn when the server starts', async function () {
            const harness = makeHarness();

            expect(await harness.host.ensureServer()).to.deep.equal({ok: true});

            expect(vscode.warnings).to.deep.equal([]);
            expect(harness.host.isRunning).to.equal(true);
        });

        it('starts one server for concurrent opens', async function () {
            const harness = makeHarness();

            const outcomes = await Promise.all([harness.host.ensureServer(), harness.host.ensureServer(), harness.host.ensureServer()]);

            expect(outcomes).to.deep.equal([{ok: true}, {ok: true}, {ok: true}]);
            expect(harness.clients).to.have.length(1);
            expect(harness.clients[0].startCalls).to.equal(1);
        });

        it('names the remote host in a Java reason, in the reason and in the warning', async function () {
            const harness = makeHarness();
            harness.java.result = {kind: 'notFound'};
            harness.place.text = ' on build-box (ssh-remote)';

            const outcome = await harness.host.ensureServer();
            await settle();

            const reason = 'no Java runtime found on build-box (ssh-remote) (set hexana.languageServer.javaHome or JAVA_HOME)';
            expect(outcome).to.deep.equal({ok: false, reason});
            expect(vscode.warnings[0].message)
                .to.equal(`Hexana language server is unavailable: ${reason}. Files open in the built-in viewer.`);
        });

        it('logs the reason to the output channel', async function () {
            const harness = makeHarness();
            harness.java.result = {kind: 'notFound'};

            await harness.host.ensureServer();

            expect(logChannel(vscode)!.lines.join('\n')).to.include(NO_JAVA);
        });
    });

    describe('the warning buttons', function () {
        async function warnWith(button: string | undefined): Promise<Harness> {
            vscode.warningActions.push(button);
            const harness = makeHarness();
            harness.java.result = {kind: 'notFound'};
            await harness.host.ensureServer();
            await settle();
            return harness;
        }

        const targets = (): Record<string, number> =>
            (vscode.module as { ConfigurationTarget: Record<string, number> }).ConfigurationTarget;

        it('Open Settings opens the Settings editor filtered to hexana.languageServer', async function () {
            await warnWith('Open Settings');

            expect(vscode.executedCommands).to.deep.include({
                name: 'workbench.action.openSettings',
                args: ['hexana.languageServer'],
            });
        });

        it('Show Log reveals the output channel', async function () {
            const before = logChannel(vscode)?.shown ?? 0;

            await warnWith('Show Log');

            expect(logChannel(vscode)!.shown).to.be.greaterThan(before);
        });

        it('Turn Off clears the setting in the user scope when that is where it is set', async function () {
            vscode.settingScopes['hexana.languageServer.enabled'] = {globalValue: true};

            await warnWith('Turn Off');

            expect(vscode.configUpdates).to.deep.equal([
                {key: 'hexana.languageServer.enabled', value: false, target: targets().Global},
            ]);
        });

        it('Turn Off clears the setting in the workspace scope when that is where it is set', async function () {
            vscode.settingScopes['hexana.languageServer.enabled'] = {globalValue: false, workspaceValue: true};

            await warnWith('Turn Off');

            expect(vscode.configUpdates).to.deep.equal([
                {key: 'hexana.languageServer.enabled', value: false, target: targets().Workspace},
            ]);
        });

        it('Turn Off clears the setting in the folder scope when that is the most specific', async function () {
            vscode.settingScopes['hexana.languageServer.enabled'] = {
                globalValue: false, workspaceValue: false, workspaceFolderValue: true,
            };

            await warnWith('Turn Off');

            expect(vscode.configUpdates).to.deep.equal([
                {key: 'hexana.languageServer.enabled', value: false, target: targets().WorkspaceFolder},
            ]);
        });

        it('changes no setting when the warning is dismissed', async function () {
            await warnWith(undefined);

            expect(vscode.configUpdates).to.deep.equal([]);
            expect(vscode.executedCommands.filter((entry) => entry.name === 'workbench.action.openSettings')).to.have.length(0);
        });
    });

    describe('the editor router', function () {
        for (const testCase of CASES) {
            it(`opens the file in the built-in viewer on ${testCase.name}, with the fallback reason`, async function () {
                const harness = harnessFor(testCase);
                const calls: Array<{ uri: UriLike; fallback?: { reason: string } }> = [];
                const router = routerFor(harness, calls);
                const panel = {webview: new FakeWebview()};

                const first = await router.openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
                const secondPanel = {webview: new FakeWebview()};
                const second = await router.openEditor(secondPanel, fileUri('/work/other.elf'), 'other.elf');
                await settle();

                const expected = {reason: `The Hexana language server is unavailable: ${testCase.reason}.`};
                expect(first.mode).to.equal('builtin');
                expect(second.mode).to.equal('builtin');
                expect(calls.map((call) => call.fallback)).to.deep.equal([expected, expected]);
                expect(panel.webview.ofType('load-wasm')[0].languageServerFallback).to.deep.equal(expected);
                expect(secondPanel.webview.ofType('load-wasm')[0].languageServerFallback).to.deep.equal(expected);
                expect(panel.webview.ofType('load-remote')).to.have.length(0);
                expect(vscode.warnings, 'one warning per window, not per file').to.have.length(1);
            });
        }

        it('serves a file through the server when it starts', async function () {
            const harness = makeHarness();
            const calls: Array<{ uri: UriLike; fallback?: { reason: string } }> = [];
            const panel = {webview: new FakeWebview()};

            const outcome = await routerFor(harness, calls).openEditor(panel, fileUri('/work/app.elf'), 'app.elf');
            await settle();

            expect(outcome.mode).to.equal('server');
            expect(calls).to.have.length(0);
            expect(panel.webview.ofType('load-remote')).to.have.length(1);
            expect(panel.webview.ofType('load-wasm')).to.have.length(0);
            expect(vscode.warnings).to.have.length(0);
        });
    });
});
