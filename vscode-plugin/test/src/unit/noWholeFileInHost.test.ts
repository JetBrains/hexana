import * as childProcess from 'child_process';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import {expect} from 'chai';
import {
    CancellationLike,
    clearLsModuleCache,
    ClientFactoryOptions,
    ClientModule,
    ClientState,
    ControllerDeps,
    Disposable,
    FakeWebview,
    fileUri,
    HexanaLanguageClient,
    JavaProbe,
    JavaRuntimeModule,
    javaRuntime,
    clientModule,
    sessionModule,
    SessionModule,
    startError,
    Posted,
} from './languageServerKit';
import {LARGE_ELF_MARKER, LARGE_ELF_SIZE, LARGE_ELF_TEXT_OFFSET, writeLargeSparseElf} from '../elfFixture';
import {installVscodeMock, VscodeMock} from './vscode-mock';

/**
 * The "never the whole file" proof, against the real server process.
 *
 * It needs a Java 22 or later (`HEXANA_TEST_JAVA_HOME`) and the server jars in `vscode-plugin/server/lib` (built by
 * `:vscode-plugin:assembleExtensionAssets`). Without them the suite skips and says why, unless
 * `HEXANA_REQUIRE_LSP_TESTS=1`, which turns every missing prerequisite into a failure. The production modules are
 * loaded first in both cases, so a missing module fails a required run.
 *
 *   HEXANA_REQUIRE_LSP_TESTS=1 HEXANA_TEST_JAVA_HOME=<jdk 22+> npm run unit
 */

const PAGE = 64 * 1024;
const GIB = 1024 * 1024 * 1024;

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

/** A just-enough LSP client over a child process, standing in for vscode-languageclient in this test. */
class StdioLanguageClient implements HexanaLanguageClient {
    public state: ClientState = 'stopped';
    private child: childProcess.ChildProcessWithoutNullStreams | undefined;
    private buffer: Buffer = Buffer.alloc(0);
    private nextId = 1;
    private readonly pending = new Map<number, { resolve(value: any): void; reject(error: Error): void }>();
    private readonly handlers = new Map<string, Array<(params: any) => void>>();
    private readonly stateListeners: Array<(change: { oldState: ClientState; newState: ClientState }) => void> = [];
    private exit: { code: number | null } | undefined;
    private stopping = false;

    constructor(private readonly options: ClientFactoryOptions) {}

    private setState(newState: ClientState): void {
        const oldState = this.state;
        this.state = newState;
        this.stateListeners.forEach((listener) => listener({oldState, newState}));
    }

    public async start(): Promise<void> {
        this.setState('starting');
        this.exit = undefined;
        this.stopping = false;
        const child = childProcess.spawn(this.options.launch.command, this.options.launch.args, {shell: false});
        this.child = child;
        child.stdout.on('data', (chunk: Buffer) => this.onData(chunk));
        child.stderr.on('data', (chunk: Buffer) => this.options.log(String(chunk).trimEnd()));
        child.on('exit', (code) => {
            this.exit = {code};
            const wasRunning = this.state === 'running';
            for (const waiting of this.pending.values()) {
                waiting.reject(new Error('Connection is closed.'));
            }
            this.pending.clear();
            this.setState('stopped');
            if (wasRunning && !this.stopping && this.options.onServerClosed() === 'restart') {
                void this.start();
            }
        });
        let result: any;
        try {
            result = await this.rpc('initialize', {
                processId: process.pid,
                rootUri: null,
                capabilities: {},
                initializationOptions: {protocolVersion: 2, clientVersion: 'test'},
            });
        } catch (error) {
            // The exit handler may have set it while awaiting; TS narrowed it to undefined above.
            const exit = this.exit as { code: number | null } | undefined;
            if (exit) {
                throw startError('exited', exit.code ?? undefined);
            }
            throw (error as { code?: number }).code === -32602 ? startError('protocolMismatch') : error;
        }
        if (result?.capabilities?.experimental?.hexana?.protocolVersion !== 2) {
            throw startError('protocolMismatch');
        }
        this.write({jsonrpc: '2.0', method: 'initialized', params: {}});
        this.setState('running');
    }

    public async stop(): Promise<void> {
        const child = this.child;
        if (!child || this.exit) {
            this.setState('stopped');
            return;
        }
        this.stopping = true;
        const exited = new Promise<void>((resolve) => child.once('exit', () => resolve()));
        try {
            await this.rpc('shutdown', null);
            this.write({jsonrpc: '2.0', method: 'exit'});
        } catch {
            child.kill();
        }
        const timer = setTimeout(() => child.kill('SIGKILL'), 5000);
        await exited;
        clearTimeout(timer);
    }

    public sendRequest<R>(method: string, params?: unknown, token?: CancellationLike): Promise<R> {
        return this.rpc(method, params, token) as Promise<R>;
    }

    public async sendNotification(method: string, params?: unknown): Promise<void> {
        this.write({jsonrpc: '2.0', method, params});
    }

    public onNotification(method: string, handler: (params: any) => void): Disposable {
        const list = this.handlers.get(method) ?? [];
        list.push(handler);
        this.handlers.set(method, list);
        return {dispose: () => { this.handlers.set(method, list.filter((candidate) => candidate !== handler)); }};
    }

    public onDidChangeState(listener: (change: { oldState: ClientState; newState: ClientState }) => void): Disposable {
        this.stateListeners.push(listener);
        return {dispose: () => { this.stateListeners.splice(this.stateListeners.indexOf(listener), 1); }};
    }

    private rpc(method: string, params: unknown, token?: CancellationLike): Promise<any> {
        const id = this.nextId++;
        return new Promise((resolve, reject) => {
            this.pending.set(id, {resolve, reject});
            token?.onCancellationRequested(() => this.write({jsonrpc: '2.0', method: '$/cancelRequest', params: {id}}));
            this.write({jsonrpc: '2.0', id, method, params});
        });
    }

    private write(message: unknown): void {
        const body = Buffer.from(JSON.stringify(message), 'utf8');
        this.child?.stdin.write(Buffer.concat([Buffer.from(`Content-Length: ${body.length}\r\n\r\n`, 'ascii'), body]));
    }

    private onData(chunk: Buffer): void {
        this.buffer = Buffer.concat([this.buffer, chunk]);
        for (;;) {
            const headerEnd = this.buffer.indexOf('\r\n\r\n');
            if (headerEnd < 0) {
                return;
            }
            const length = Number(/Content-Length: (\d+)/i.exec(this.buffer.subarray(0, headerEnd).toString('ascii'))?.[1]);
            const total = headerEnd + 4 + length;
            if (this.buffer.length < total) {
                return;
            }
            const message = JSON.parse(this.buffer.subarray(headerEnd + 4, total).toString('utf8'));
            this.buffer = this.buffer.subarray(total);
            this.dispatch(message);
        }
    }

    private dispatch(message: any): void {
        if (message.method === undefined) {
            const waiting = this.pending.get(message.id);
            this.pending.delete(message.id);
            if (message.error) {
                waiting?.reject(Object.assign(new Error(message.error.message), {code: message.error.code, data: message.error.data}));
            } else {
                waiting?.resolve(message.result);
            }
        } else if (message.id !== undefined) {
            this.write({jsonrpc: '2.0', id: message.id, result: null});
        } else {
            (this.handlers.get(message.method) ?? []).forEach((handler) => handler(message.params));
        }
    }
}

function realProbe(): JavaProbe {
    return {
        env: process.env,
        platform: process.platform,
        isFile: (file) => fs.existsSync(file) && fs.statSync(file).isFile(),
        exec: (file, args) => new Promise((resolve) => {
            childProcess.execFile(file, args, (error, stdout, stderr) => {
                const code = (error as { code?: unknown } | null)?.code;
                resolve({stdout: String(stdout), stderr: String(stderr), exitCode: error ? (typeof code === 'number' ? code : 1) : 0});
            });
        }),
    };
}

describe('no whole file in the host (real server)', function () {
    this.timeout(300_000);

    let vscode: VscodeMock;
    let dir: string;
    let modules: { client: ClientModule; session: SessionModule; java: JavaRuntimeModule };

    before(function () {
        this.timeout(120_000);
        vscode = installVscodeMock();
        clearLsModuleCache();
        const required = process.env.HEXANA_REQUIRE_LSP_TESTS === '1';
        const problems: string[] = [];

        try {
            modules = {client: clientModule(), session: sessionModule(), java: javaRuntime()};
        } catch (error) {
            problems.push(`the production modules did not load (${(error as Error).message.split('\n')[0]})`);
        }
        const javaHome = process.env.HEXANA_TEST_JAVA_HOME;
        if (!javaHome) {
            problems.push('HEXANA_TEST_JAVA_HOME is not set (a Java 22 or later home)');
        }
        const serverLib = path.join(extensionDir(), 'server', 'lib');
        if (!fs.existsSync(serverLib)) {
            problems.push(`${serverLib} does not exist (run :vscode-plugin:assembleExtensionAssets)`);
        }

        if (problems.length > 0) {
            const text = `no-whole-file proof cannot run: ${problems.join('; ')}`;
            if (required) {
                throw new Error(`${text}. HEXANA_REQUIRE_LSP_TESTS=1 makes this a failure.`);
            }
            console.log(`[noWholeFileInHost] SKIPPED: ${text}`);
            this.skip();
        }
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-whole-file-'));
    });

    after(function () {
        vscode?.restore();
        clearLsModuleCache();
        if (dir) {
            fs.rmSync(dir, {recursive: true, force: true});
        }
    });

    it('serves a 3 GiB file through the session without reading or posting it whole', async function () {
        const file = writeLargeSparseElf(path.join(dir, 'big.elf'));

        // What the host reads of the document itself, by every route it could take.
        const hostReads = {handleReads: [] as number[], opens: 0, workspaceReads: 0, otherFileReads: 0};
        // The real module object, not the `import * as fs` view of it: that one is a copy whose properties cannot be set.
        const realFs = require('fs') as {
            promises: Record<string, (...args: any[]) => any>;
            readFileSync: (...args: unknown[]) => unknown;
        };
        const promises = realFs.promises;
        const originalOpen = promises.open;
        const originalReadFile = promises.readFile;
        const originalReadFileSync = realFs.readFileSync;
        promises.open = async function (target: unknown, ...rest: unknown[]): Promise<unknown> {
            const handle = await originalOpen.call(promises, target, ...rest);
            if (String(target) !== file) {
                return handle;
            }
            hostReads.opens++;
            return new Proxy(handle, {
                get(object, property) {
                    const value = Reflect.get(object, property, object);
                    if (property === 'read') {
                        return async (...args: unknown[]) => {
                            const result = await object.read(...args);
                            hostReads.handleReads.push(result.bytesRead);
                            return result;
                        };
                    }
                    return typeof value === 'function' ? value.bind(object) : value;
                },
            });
        };
        promises.readFile = async function (target: unknown, ...rest: unknown[]): Promise<unknown> {
            if (String(target) === file) {
                hostReads.otherFileReads++;
            }
            return originalReadFile.call(promises, target, ...rest);
        };
        realFs.readFileSync = function (target: unknown, ...rest: unknown[]): unknown {
            if (String(target) === file) {
                hostReads.otherFileReads++;
            }
            return originalReadFileSync(target, ...rest);
        };
        (vscode.module as { workspace: Record<string, unknown> }).workspace.fs = {
            readFile: async () => { hostReads.workspaceReads++; return new Uint8Array(0); },
            stat: async () => ({size: LARGE_ELF_SIZE, type: 1}),
        };

        const largeFiles = require('../../../src/largeFiles') as {
            readPrefix(uri: unknown, length: number): Promise<Uint8Array>;
        };
        const prefixReads: number[] = [];
        const captured: Array<{ fileName: string; prefixBytes: number; fileSize: number }> = [];
        const webview = new FakeWebview();
        const deps: ControllerDeps = {
            extensionPath: extensionDir(),
            extensionVersion: 'test',
            discoverJava: () => modules.java.discoverJava(process.env.HEXANA_TEST_JAVA_HOME!, realProbe()),
            serverFilesPresent: () => true,
            createClient: (options) => new StdioLanguageClient(options),
            initializeTimeoutMs: 60_000,
            place: () => '',
        };
        const host = modules.client.createLanguageServerController(deps);
        const session = modules.session.createRemoteDocumentSession({
            host,
            webview,
            uri: fileUri(file),
            fileName: 'big.elf',
            analytics: {
                readPrefix: async (uri, length) => { prefixReads.push(length); return largeFiles.readPrefix(uri, length); },
                captureOpened: (fileName, prefix, fileSize) => { captured.push({fileName, prefixBytes: prefix.byteLength, fileSize}); },
            },
        });

        let requestSeq = 0;
        const reply = async (type: string, requestId: string): Promise<Posted> => {
            const deadline = Date.now() + 120_000;
            for (;;) {
                const found = webview.posted.find((message) => message.type === type && message.requestId === requestId);
                if (found) {
                    return found;
                }
                if (Date.now() > deadline) {
                    throw new Error(`no ${type} for ${requestId}; posted: ${webview.types().join(', ')}`);
                }
                await new Promise((resolve) => setTimeout(resolve, 10));
            }
        };
        const remote = async (method: string, params: Posted): Promise<any> => {
            const requestId = `r${++requestSeq}`;
            await session.handleMessage({type: 'remote-request', requestId, method, params});
            const response = await reply('remote-response', requestId);
            expect(response.error, `${method}: ${JSON.stringify(response.error)}`).to.equal(undefined);
            return response.result;
        };
        const page = async (offset: number): Promise<Uint8Array> => {
            const requestId = `p${++requestSeq}`;
            await session.handleMessage({type: 'read-byte-range', requestId, offset, length: PAGE});
            const response = await reply('byte-range-content', requestId);
            expect(response.error, `page at ${offset}`).to.equal(undefined);
            return response.data as Uint8Array;
        };

        try {
            expect(await session.open()).to.deep.equal({kind: 'serving'});

            // 16 pages: the header, the marker at 2.5 GiB, the section table past 3 GiB, and zeros between.
            const offsets = [0, LARGE_ELF_TEXT_OFFSET, 3 * GIB, ...Array.from({length: 13}, (_, i) => (i + 1) * PAGE)];
            const pages: Uint8Array[] = [];
            for (const offset of offsets) {
                pages.push(await page(offset));
            }
            expect(Array.from(pages[0].subarray(0, 4)), 'ELF magic').to.deep.equal([0x7f, 0x45, 0x4c, 0x46]);
            expect(Buffer.from(pages[1].subarray(0, LARGE_ELF_MARKER.length)).toString('latin1'), 'marker at 2.5 GiB')
                .to.equal('HEXANA-MARKER-2.5GiB');
            expect(pages[2].byteLength, 'the page at 3 GiB is clipped at the end of the file').to.equal(0x1000);

            const structure = await remote('hexana/structure', {});
            expect(structure.structureRanges.some((range: { offset: number }) => range.offset > 2 ** 31),
                'a structure past 2 GiB').to.equal(true);

            const {placeholders} = await remote('hexana/tabs', {});
            expect(placeholders.length, 'tab placeholders').to.be.greaterThan(0);
            const tabs: Array<{ id: string; rowCount: number }> = [];
            for (const placeholder of placeholders) {
                tabs.push(...(await remote('hexana/tab', {placeholderId: placeholder.id})).tabs);
            }
            const withRows = tabs.filter((tab) => tab.rowCount > 0).slice(0, 2);
            expect(withRows.length, 'at least one table with rows').to.be.greaterThan(0);
            for (const tab of withRows) {
                const rows = await remote('hexana/tableRows', {tabId: tab.id, from: 0, count: 100});
                expect(rows.rows.length).to.equal(Math.min(100, tab.rowCount));
            }

            const searchId = `s${++requestSeq}`;
            await session.handleMessage({
                type: 'search-bytes', requestId: searchId, pattern: Array.from(LARGE_ELF_MARKER), from: 0, reverse: false,
            });
            expect((await reply('search-bytes-result', searchId)).offset, 'the marker is searchable').to.equal(LARGE_ELF_TEXT_OFFSET);

            // The proof: bytes posted, bytes read by the host, and what was never posted.
            const rangeReplies = webview.ofType('byte-range-content');
            const postedBytes = rangeReplies.reduce((sum, message) => sum + (message.data as Uint8Array).byteLength, 0);
            const jsonBytes = webview.posted
                .filter((message) => message.type !== 'byte-range-content')
                .reduce((sum, message) => sum + JSON.stringify(message).length, 0);
            expect(postedBytes, 'raw bytes posted').to.be.at.most(16 * PAGE);
            for (const message of rangeReplies) {
                expect((message.data as Uint8Array).byteLength).to.be.at.most(PAGE);
            }
            expect(jsonBytes, 'everything else posted is small JSON').to.be.lessThan(1024 * 1024);
            expect(webview.ofType('load-wasm'), 'no whole-file payload').to.have.length(0);
            expect(webview.ofType('load-remote')).to.have.length(1);
            expect(webview.ofType('load-remote')[0].open.fileSize).to.equal(LARGE_ELF_SIZE);
            expect(webview.ofType('load-remote')[0].open.format.structureTab, 'no fixed Sections tab for ELF').to.equal(false);

            expect(prefixReads, 'one analytics prefix, 64 KiB').to.deep.equal([PAGE]);
            expect(captured).to.have.length(1);
            expect(captured[0].prefixBytes).to.be.at.most(PAGE);
            expect(captured[0].fileSize).to.equal(LARGE_ELF_SIZE);
            expect(hostReads.handleReads.reduce((sum, bytes) => sum + bytes, 0), 'bytes the host read of the document')
                .to.be.at.most(PAGE);
            expect(hostReads.opens, 'the host opened the document once, for the prefix').to.equal(1);
            expect(hostReads.workspaceReads, 'workspace.fs.readFile').to.equal(0);
            expect(hostReads.otherFileReads, 'readFile / readFileSync on the document').to.equal(0);
        } finally {
            promises.open = originalOpen;
            promises.readFile = originalReadFile;
            realFs.readFileSync = originalReadFileSync;
            await session.dispose();
            await host.dispose();
        }
    });
});
