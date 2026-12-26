import * as fs from 'fs';
import Module = require('module');
import * as os from 'os';
import * as path from 'path';
import {expect} from 'chai';
import {
    CancellationLike,
    clearLsModuleCache,
    ClientFactoryOptions,
    clientModule,
    ClientModule,
    ControllerDeps,
    extensionDir,
    FakeWebview,
    fileUri,
    HexanaLanguageClient,
    javaRuntime,
    JavaRuntimeModule,
    LanguageServerHost,
    realProbe,
    requireRealServer,
    sessionModule,
    SessionModule,
    settle,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

/**
 * Documents really close on the real server, through the production adapter and the real vscode-languageclient: a fake
 * client cannot see how the library serializes the arguments of `sendRequest`. Prerequisites as in
 * `noWholeFileInHost.test.ts`.
 */

/**
 * vscode-languageclient subclasses and subscribes to much of the `vscode` API while it loads and starts. Every member
 * the shared mock lacks becomes an empty class (capitalized), an event (`on*`) or a function returning nothing.
 */
function completeVscode(base: Record<string, any>): Record<string, any> {
    const noEvent = () => ({dispose: () => undefined});
    const namespace = (members: Record<string, any>): Record<string, any> => new Proxy(members, {
        get(target, key) {
            if (key in target || typeof key !== 'string' || key === 'then' || key === '__esModule') {
                return Reflect.get(target, key);
            }
            if (/^on[A-Z]/.test(key)) return noEvent;
            if (/^[A-Z]/.test(key)) return (target[key] = class {});
            return () => undefined;
        },
    });
    return namespace({
        ...base,
        version: '1.102.0',
        env: namespace({...base.env, appName: 'test', language: 'en'}),
        window: namespace({...base.window, tabGroups: namespace({all: []}), visibleTextEditors: []}),
        workspace: namespace({...base.workspace, textDocuments: [], notebookDocuments: [], workspaceFolders: undefined}),
        languages: namespace({createDiagnosticCollection: () => ({dispose: () => undefined, clear: () => undefined})}),
        commands: namespace({...base.commands}),
        notebooks: namespace({}),
        extensions: namespace({}),
    });
}

/** Drops the extension's npm dependencies, which hold on to the `vscode` module they were loaded with. */
function clearExtensionDependencies(): void {
    const root = path.join(extensionDir(), 'node_modules') + path.sep;
    Object.keys(require.cache).filter((key) => key.startsWith(root)).forEach((key) => delete require.cache[key]);
}

describe('closing documents (real client and server)', function () {
    this.timeout(120_000);

    let vscode: VscodeMock;
    let restoreLoad: (() => void) | undefined;
    let dir: string;
    let file: string;
    let host: LanguageServerHost | undefined;
    let modules: {
        client: ClientModule;
        session: SessionModule;
        java: JavaRuntimeModule;
        createClient(options: ClientFactoryOptions): HexanaLanguageClient;
    };

    before(function () {
        vscode = installVscodeMock();
        const loader = Module as unknown as { _load: (...args: unknown[]) => unknown };
        const load = loader._load;
        const complete = completeVscode(vscode.module as Record<string, any>);
        loader._load = (...args: unknown[]) => args[0] === 'vscode' ? complete : load(...args);
        restoreLoad = () => { loader._load = load; };
        clearLsModuleCache();
        clearExtensionDependencies();

        requireRealServer(this, 'languageClientClose', 'the close proof', () => {
            const adapter = require('../../../src/languageServer/languageClientAdapter') as {
                createVscodeLanguageClient(options: ClientFactoryOptions): HexanaLanguageClient;
            };
            modules = {
                client: clientModule(),
                session: sessionModule(),
                java: javaRuntime(),
                createClient: adapter.createVscodeLanguageClient,
            };
        });
    });

    beforeEach(function () {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-close-'));
        file = path.join(dir, 'data.bin');
        fs.writeFileSync(file, Buffer.alloc(4096, 7));
        const deps: ControllerDeps = {
            extensionPath: extensionDir(),
            extensionVersion: 'test',
            discoverJava: () => modules.java.discoverJava(process.env.HEXANA_TEST_JAVA_HOME!, realProbe()),
            serverFilesPresent: () => true,
            createClient: modules.createClient,
            initializeTimeoutMs: 60_000,
            place: () => '',
        };
        host = modules.client.createLanguageServerController(deps);
    });

    afterEach(async function () {
        await host?.dispose();
        host = undefined;
        if (dir) fs.rmSync(dir, {recursive: true, force: true});
    });

    after(function () {
        restoreLoad?.();
        vscode?.restore();
        clearLsModuleCache();
        clearExtensionDependencies();
    });

    async function openSession() {
        const webview = new FakeWebview();
        const session = modules.session.createRemoteDocumentSession({
            host: host!,
            webview,
            uri: fileUri(file),
            fileName: 'data.bin',
        });
        expect(await session.open()).to.deep.equal({kind: 'serving'});
        const docIds = (): string[] => webview.ofType('load-remote').map((message) => message.open.docId as string);
        return {session, webview, docIds};
    }

    /** `'served'`, or the error kind the server answers a read of [docId] with. */
    async function probe(docId: string): Promise<string> {
        const token: CancellationLike = {isCancellationRequested: false, onCancellationRequested: () => ({dispose: () => undefined})};
        try {
            await host!.request('hexana/readRange', {docId, offset: 0, length: 1}, token);
            return 'served';
        } catch (error) {
            return (error as { data?: { kind?: string } }).data?.kind ?? String(error);
        }
    }

    async function until(condition: () => boolean | Promise<boolean>, what: string): Promise<void> {
        const deadline = Date.now() + 30_000;
        while (!await condition()) {
            if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
            await settle();
        }
    }

    it('sends a request without a token with its params by name', async function () {
        expect(await host!.ensureServer()).to.deep.equal({ok: true});
        const opened = await host!.request<{ docId: string }>('hexana/open', {path: file});

        await host!.request('hexana/close', {docId: opened.docId});

        expect(await probe(opened.docId)).to.equal('documentNotFound');
    });

    it('drops the document of a disposed session and keeps another one on the same file', async function () {
        const first = await openSession();
        const second = await openSession();
        const [closed] = first.docIds();
        const [kept] = second.docIds();

        await first.session.dispose();

        expect(await probe(closed)).to.equal('documentNotFound');
        expect(await probe(kept)).to.equal('served');
        await second.session.dispose();
        expect(await probe(kept)).to.equal('documentNotFound');
    });

    it('drops the old document when it reopens a file that changed on disk', async function () {
        const {session, docIds} = await openSession();
        const [old] = docIds();

        fs.writeFileSync(file, Buffer.alloc(8192, 8));
        // The next request is what makes the server notice the change.
        await probe(old);
        await until(() => docIds().length === 2, 'the reopen');

        await until(async () => await probe(old) === 'documentNotFound', 'the old document to close');
        expect(await probe(docIds()[1])).to.equal('served');
        await session.dispose();
    });

    it('disposes a session while the server is stopping', async function () {
        const {session} = await openSession();

        const stopped = host!.dispose();
        await session.dispose();
        await stopped;
    });
});
