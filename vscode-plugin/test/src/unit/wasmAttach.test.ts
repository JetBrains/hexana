import * as fs from 'fs';
import * as http from 'http';
import * as os from 'os';
import * as path from 'path';
import {AddressInfo} from 'net';
import {expect} from 'chai';
import {installVscodeMock, VscodeMock} from './vscode-mock';

interface Message {
    seq: number;
    type: string;
    command?: string;
    request_seq?: number;
    success?: boolean;
    arguments?: Record<string, unknown>;
}

interface AttachTarget {
    runtime: string;
    host: string | null;
    port: number;
    userDataDir: string | null;
    wasmPath: string | null;
    wasmPathCandidates: string[];
    needsPortDiscovery: boolean;
}

const OUT = path.join(__dirname, '..', '..', '..', '..', '..', 'out');

/**
 * Attaching `wasm` sessions to processes the extension did not start.
 * Target detection itself is the shared Kotlin `WasmAttachTarget`
 * (plugins-shared commonTest); these cases pin the VS Code plumbing around it.
 */
describe('wasm debugger attach', function () {
    let vscode: VscodeMock;

    beforeEach(function () {
        vscode = installVscodeMock();
        const mock = vscode.module as {window: {createOutputChannel?: unknown}};
        mock.window.createOutputChannel = () => ({appendLine: () => undefined});
        clearOutModuleCache();
    });

    afterEach(function () {
        vscode.restore();
        clearOutModuleCache();
    });

    describe('gdbstub attach through lldb-dap', function () {
        it('forwards attach as the launched-session process connect and restores the response command', function () {
            const {LldbDapProxy} = require(path.join(OUT, 'LldbDapDebugAdapter'));
            const proxy = new LldbDapProxy('unused', [], false);
            const forwarded: Message[] = [];
            (proxy as any).process = {stdin: {write: (data: string) => forwarded.push(parseDap(data))}, kill: () => true};
            const received: Message[] = [];
            proxy.onDidSendMessage((m: Message) => received.push(m));
            proxy.setAttachEndpoint('127.0.0.1', 1234);

            proxy.handleMessage({seq: 3, type: 'request', command: 'attach', arguments: {runtime: 'wasmtime'}});
            expect(forwarded[0].command).to.equal('launch');
            expect(forwarded[0].arguments).to.include({stopOnEntry: true, runtime: 'wasmtime'});
            expect(forwarded[0].arguments!.launchCommands)
                .to.deep.equal(['process connect --plugin wasm connect://127.0.0.1:1234']);

            proxy.onStdoutData(dapFrame({seq: 1, type: 'response', request_seq: 3, command: 'launch', success: true}));
            expect(received[0].command).to.equal('attach');
            expect(received[0].request_seq).to.equal(3);

            proxy.handleMessage({seq: 9, type: 'request', command: 'disconnect', arguments: {restart: false}});
            expect(forwarded[1].arguments).to.deep.equal({restart: false, terminateDebuggee: false});
            proxy.dispose();
        });

        it('leaves launched sessions untouched', function () {
            const {LldbDapProxy} = require(path.join(OUT, 'LldbDapDebugAdapter'));
            const proxy = new LldbDapProxy('unused', [], false);
            const forwarded: Message[] = [];
            (proxy as any).process = {stdin: {write: (data: string) => forwarded.push(parseDap(data))}, kill: () => true};

            proxy.handleMessage({seq: 3, type: 'request', command: 'launch', arguments: {}});
            proxy.handleMessage({seq: 4, type: 'request', command: 'disconnect', arguments: {}});
            expect(forwarded.map((m) => m.command)).to.deep.equal(['launch', 'disconnect']);
            expect(forwarded[1].arguments).to.deep.equal({});
            proxy.dispose();
        });
    });

    describe('process listing', function () {
        it('parses ps rows with parent pids and executables', function () {
            const {parseUnixProcessList, parseUnixCommList} = require(path.join(OUT, 'WasmAttach'));
            expect(parseUnixProcessList('  42     1 wasmtime run -g 127.0.0.1:1234 app.wasm\n   7   0 \n  x junk\n'))
                .to.deep.equal([{pid: 42, ppid: 1, commandLine: 'wasmtime run -g 127.0.0.1:1234 app.wasm'}]);
            expect([...parseUnixCommList('  42 /Users/me/my tools/wasmtime\n').entries()])
                .to.deep.equal([[42, '/Users/me/my tools/wasmtime']]);
        });

        it('parses PowerShell Win32_Process rows', function () {
            const {parseWindowsProcessList} = require(path.join(OUT, 'WasmAttach'));
            const out = '4\t0\t\t\r\n1200\t900\tC:\\Program Files\\nodejs\\node.exe\t"C:\\Program Files\\nodejs\\node.exe" --inspect app.js\r\n';
            expect(parseWindowsProcessList(out)).to.deep.equal([{
                pid: 1200,
                ppid: 900,
                commandLine: '"C:\\Program Files\\nodejs\\node.exe" --inspect app.js',
                executable: 'C:\\Program Files\\nodejs\\node.exe',
            }]);
        });

        it('detects a macOS process whose executable path has spaces', function () {
            const {detectProcess} = require(path.join(OUT, 'WasmAttach'));
            if (process.platform === 'linux') this.skip(); // Linux reads /proc/<pid>/cmdline instead
            const target = detectProcess({
                pid: -1,
                ppid: 1,
                commandLine: '/Users/me/my tools/iwasm -g=127.0.0.1:1234 /Users/me/my wasm/app.wasm',
                executable: '/Users/me/my tools/iwasm',
            });
            if (target === null && process.platform === 'win32') this.skip(); // Windows tokenizing of a Unix line
            expect(target).to.include({runtime: 'wamr', port: 1234, wasmPath: 'wasm/app.wasm'});
            expect(target.wasmPathCandidates).to.deep.equal(['/Users/me/my wasm/app.wasm', 'wasm/app.wasm']);
        });
    });

    describe('endpoint resolution', function () {
        let tempRoot: string;
        let server: http.Server | undefined;

        beforeEach(function () {
            tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-attach-test-'));
        });

        afterEach(function () {
            server?.close();
            server = undefined;
            fs.rmSync(tempRoot, {recursive: true, force: true});
        });

        it('reads DevToolsActivePort', function () {
            const {readDevToolsActivePort} = require(path.join(OUT, 'WasmAttach'));
            fs.writeFileSync(path.join(tempRoot, 'DevToolsActivePort'), '53111\n/devtools/browser/abc\n');
            expect(readDevToolsActivePort(tempRoot)).to.equal(53111);
            expect(readDevToolsActivePort(path.join(tempRoot, 'missing'))).to.equal(undefined);
        });

        it('finds the Node.js inspector and the first browser page', async function () {
            const {resolveCdpAttachWebSocketUrl} = require(path.join(OUT, 'WasmAttach'));
            const port = await serve({
                '/json/list': [{type: 'node', webSocketDebuggerUrl: 'ws://127.0.0.1/node-target'}],
                '/json': [
                    {type: 'service_worker', webSocketDebuggerUrl: 'ws://127.0.0.1/worker'},
                    {type: 'page', webSocketDebuggerUrl: 'ws://127.0.0.1/page'},
                ],
            });
            expect(await resolveCdpAttachWebSocketUrl({runtime: 'nodejs', host: '127.0.0.1', port}))
                .to.equal('ws://127.0.0.1/node-target');

            fs.writeFileSync(path.join(tempRoot, 'DevToolsActivePort'), `${port}\n`);
            expect(await resolveCdpAttachWebSocketUrl({runtime: 'browser', port: 0, userDataDir: tempRoot}))
                .to.equal('ws://127.0.0.1/page');
        });

        describe('browser tab choice', function () {
            const tabs = [
                {id: 'A', type: 'page', title: 'Wasm demo', url: 'http://localhost:8080/demo.html',
                    webSocketDebuggerUrl: 'ws://127.0.0.1/page/A'},
                {id: 'N', type: 'page', title: 'New Tab', url: 'chrome://newtab/',
                    webSocketDebuggerUrl: 'ws://127.0.0.1/page/N'},
                {id: 'B', type: 'page', title: 'Docs', url: 'https://example.com/docs',
                    webSocketDebuggerUrl: 'ws://127.0.0.1/page/B'},
            ];
            let picks: Array<{items: Array<{label: string; description?: string}>}>;
            let answer: (items: any[]) => any;
            let errors: string[];

            beforeEach(function () {
                picks = [];
                errors = [];
                answer = (items) => items[1];
                const mock = vscode.module as {window: Record<string, unknown>};
                mock.window.showQuickPick = async (items: any[]) => {
                    picks.push({items});
                    return answer(items);
                };
                mock.window.showErrorMessage = async (message: string) => { errors.push(message); };
            });

            it('asks which tab when several are open, leaving out browser pages', async function () {
                const {resolveCdpAttachWebSocketUrl} = require(path.join(OUT, 'WasmAttach'));
                const port = await serve({'/json': tabs});
                expect(await resolveCdpAttachWebSocketUrl({runtime: 'browser', port})).to.equal('ws://127.0.0.1/page/B');
                expect(picks).to.have.length(1);
                expect(picks[0].items.map((i) => [i.label, i.description])).to.deep.equal([
                    ['Wasm demo', 'http://localhost:8080/demo.html'],
                    ['Docs', 'https://example.com/docs'],
                ]);
            });

            it('takes the tab pageUrl matches without asking', async function () {
                const {resolveCdpAttachWebSocketUrl} = require(path.join(OUT, 'WasmAttach'));
                const port = await serve({'/json': tabs});
                expect(await resolveCdpAttachWebSocketUrl({runtime: 'browser', port, pageUrl: 'localhost:8080'}))
                    .to.equal('ws://127.0.0.1/page/A');
                expect(picks).to.have.length(0);
            });

            it('ends quietly when the choice is dismissed, and explains a pageUrl that matches nothing', async function () {
                const {resolveAttachConfiguration} = require(path.join(OUT, 'WasmAttach'));
                const port = await serve({'/json': tabs});
                answer = () => undefined;
                expect(await resolveAttachConfiguration(undefined, {request: 'attach', runtime: 'browser', port}))
                    .to.equal(undefined);
                expect(errors).to.deep.equal([]);

                expect(await resolveAttachConfiguration(undefined, {request: 'attach', runtime: 'browser', port, pageUrl: 'nope'}))
                    .to.equal(undefined);
                expect(errors).to.have.length(1);
                expect(errors[0]).to.contain("no tab matches pageUrl 'nope'");
                expect(errors[0]).to.contain('http://localhost:8080/demo.html');
            });
        });

        it('fails clearly when nothing answers', async function () {
            const {resolveCdpAttachWebSocketUrl} = require(path.join(OUT, 'WasmAttach'));
            const port = await serve({});
            server!.close();
            server = undefined;
            let error: unknown;
            try {
                await resolveCdpAttachWebSocketUrl({runtime: 'nodejs', port});
            } catch (e) {
                error = e;
            }
            expect(String(error)).to.contain(`no Node.js inspector answered at 127.0.0.1:${port}`);
        });

        it('resolves module path candidates, longest first', function () {
            const {resolveModulePath} = require(path.join(OUT, 'WasmAttach'));
            fs.mkdirSync(path.join(tempRoot, 'my wasm'));
            const module = path.join(tempRoot, 'my wasm', 'app.wasm');
            fs.writeFileSync(module, Buffer.from([0, 0x61, 0x73, 0x6d]));
            const folder = {uri: {fsPath: tempRoot}};
            expect(resolveModulePath([module], -1, undefined)).to.equal(module);
            expect(resolveModulePath([path.join('my wasm', 'app.wasm')], -1, folder)).to.equal(module);
            // What a quote-dropping listing leaves of the path, rejoined by the detector.
            expect(resolveModulePath([module, path.join('wasm', 'app.wasm')], -1, folder)).to.equal(module);
            expect(resolveModulePath(['missing.wasm'], -1, folder)).to.equal(undefined);
        });

        it('discovers an inspector on an OS-chosen port of the process', async function () {
            const {discoverEndpoint} = require(path.join(OUT, 'WasmAttach'));
            // This test process plays the Node.js process started with --inspect=0.
            const port = await serve({'/json/list': [{type: 'node', webSocketDebuggerUrl: 'ws://127.0.0.1/self'}]});
            const config: Record<string, unknown> = {runtime: 'nodejs', port: 0};
            await discoverEndpoint(config, process.pid);
            expect(config).to.include({port, wsUrl: 'ws://127.0.0.1/self'});
        });

        it('takes the single listening port of a gdbstub on an OS-chosen port', async function () {
            const {discoverEndpoint} = require(path.join(OUT, 'WasmAttach'));
            const port = await serve({});
            const config: Record<string, unknown> = {runtime: 'wasmtime', port: 0};
            await discoverEndpoint(config, process.pid);
            expect(config).to.include({host: '127.0.0.1', port});
        });

        it('discovers a browser on the endpoint that has a page, keeping its host', async function () {
            const {discoverEndpoint, resolveCdpAttachWebSocketUrl} = require(path.join(OUT, 'WasmAttach'));
            const listen = (host: string, routes: Record<string, unknown>) =>
                new Promise<{srv: http.Server; port: number} | undefined>((resolve) => {
                    const srv = http.createServer((req, res) => {
                        const body = routes[req.url ?? ''];
                        res.statusCode = body ? 200 : 404;
                        res.end(body ? JSON.stringify(body) : '');
                    });
                    srv.once('error', () => resolve(undefined));
                    srv.listen(0, host, () => resolve({srv, port: (srv.address() as AddressInfo).port}));
                });
            // An endpoint answering with no target, and the browser itself on IPv6 loopback only.
            const empty = await listen('127.0.0.1', {'/json': []});
            const browser = await listen('::1', {'/json': [{type: 'page', url: 'http://x/', webSocketDebuggerUrl: 'ws://[::1]/page'}]});
            try {
                if (!browser) this.skip();
                const config: Record<string, unknown> = {runtime: 'browser', port: 0};
                await discoverEndpoint(config, process.pid);
                expect(config).to.include({host: '::1', port: browser!.port});
                expect(await resolveCdpAttachWebSocketUrl(config)).to.equal('ws://[::1]/page');
            } finally {
                empty?.srv.close();
                browser?.srv.close();
            }
        });

        function serve(routes: Record<string, unknown>): Promise<number> {
            return new Promise((resolve) => {
                server = http.createServer((req, res) => {
                    const body = routes[req.url ?? ''];
                    res.statusCode = body ? 200 : 404;
                    res.end(body ? JSON.stringify(body) : '');
                });
                server.listen(0, '127.0.0.1', () => resolve((server!.address() as AddressInfo).port));
            });
        }
    });

    describe('CDP sessions across page navigations', function () {
        function connectedAdapter(runtime: 'nodejs' | 'browser') {
            const {CdpDebugAdapter} = require(path.join(OUT, 'CdpDebugAdapter'));
            const adapter = new CdpDebugAdapter(runtime, {request: 'attach'}) as any;
            const ws = {
                closed: false,
                send(data: string) {
                    const {id} = JSON.parse(data);
                    setImmediate(() => adapter.handleCdpMessage(JSON.stringify({id, result: {}})));
                },
                close() { this.closed = true; },
            };
            adapter.ws = ws;
            return {adapter, ws};
        }

        function emit(adapter: any, method: string, params: unknown = {}) {
            adapter.handleCdpMessage(JSON.stringify({method, params}));
        }

        it('keeps a browser session through a navigation and forgets the old page', async function () {
            const {adapter, ws} = connectedAdapter('browser');
            await adapter.initCdpSession();
            emit(adapter, 'Debugger.scriptParsed', {scriptId: '11', url: 'wasm://wasm/abc'});
            expect(adapter.wasmScriptId).to.equal('11');

            emit(adapter, 'Runtime.executionContextDestroyed', {executionContextId: 1});
            emit(adapter, 'Runtime.executionContextsCleared');
            expect(ws.closed).to.equal(false);
            expect(adapter.wasmScriptId).to.equal(undefined);
            expect(adapter.scripts.size).to.equal(0);

            emit(adapter, 'Debugger.scriptParsed', {scriptId: '42', url: 'wasm://wasm/def'});
            expect(adapter.wasmScriptId).to.equal('42');
            adapter.disposed = true;
        });

        it('recognizes streaming-compiled modules by scriptLanguage, not only wasm:// URLs', async function () {
            const {isWasmScript, WASM_SCRIPT_URL_REGEX} = require(path.join(OUT, 'CdpDebugAdapter'));
            expect(isWasmScript('wasm://wasm/1a2b', undefined)).to.equal(true);
            expect(isWasmScript('http://127.0.0.1:8765/wasm/lib.wasm', 'WebAssembly')).to.equal(true);
            expect(isWasmScript('http://127.0.0.1:8765/web/runner.js', 'JavaScript')).to.equal(false);
            const regex = new RegExp(WASM_SCRIPT_URL_REGEX);
            expect(['wasm://wasm/1a2b', 'http://x/lib.wasm', 'http://x/lib.wasm?v=2'].every((u) => regex.test(u))).to.equal(true);
            expect(regex.test('http://x/runner.js')).to.equal(false);

            const {adapter} = connectedAdapter('browser');
            await adapter.initCdpSession();
            emit(adapter, 'Debugger.scriptParsed', {scriptId: '4', url: 'http://127.0.0.1:8765/wasm/lib.wasm', scriptLanguage: 'WebAssembly'});
            expect(adapter.wasmScriptId).to.equal('4');
            adapter.disposed = true;
        });

        it('removes the previous breakpoints of a source when its list changes', async function () {
            const {adapter} = connectedAdapter('browser');
            const sent: Array<{method: string; params: any}> = [];
            const send = adapter.ws.send.bind(adapter.ws);
            adapter.ws.send = (data: string) => { sent.push(JSON.parse(data)); send(data); };
            adapter.cdpReadyResolve();
            adapter.breakpoints.set('bp-1', {id: 1, source: {path: '/src/tick.c'}, line: 24});
            adapter.breakpoints.set('bp-2', {id: 2, source: {path: '/src/other.c'}, line: 3});
            adapter.wasmBreakpointOffsets.set(109, 'bp-1');
            const responses: any[] = [];
            adapter.onDidSendMessage((m: any) => responses.push(m));

            await adapter.handleSetBreakpoints({seq: 1, type: 'request', command: 'setBreakpoints',
                arguments: {source: {path: '/src/tick.c'}, breakpoints: []}});

            expect(sent.filter((m) => m.method === 'Debugger.removeBreakpoint').map((m) => m.params.breakpointId))
                .to.deep.equal(['bp-1']);
            expect([...adapter.breakpoints.keys()]).to.deep.equal(['bp-2']);
            expect(adapter.wasmBreakpointOffsets.size).to.equal(0);
            expect(responses.find((m) => m.command === 'setBreakpoints')?.body).to.deep.equal({breakpoints: []});
            adapter.disposed = true;
        });

        it('skips a repeat hit only right after Continue, so a breakpoint in recurring code stops again', async function () {
            const {adapter, ws} = connectedAdapter('browser');
            const sent: string[] = [];
            const send = ws.send.bind(ws);
            adapter.ws.send = (data: string) => { sent.push(JSON.parse(data).method); send(data); };
            await adapter.initCdpSession();
            emit(adapter, 'Debugger.scriptParsed', {scriptId: '4', url: 'wasm://wasm/1a2b'});
            adapter.configurationDone = true;
            adapter.breakpoints.set('bp-1', {id: 1, source: {path: '/src/tick.c'}, line: 24});
            const stops: any[] = [];
            adapter.onDidSendMessage((m: any) => { if (m.event === 'stopped') stops.push(m); });
            const paused = {reason: 'other', hitBreakpoints: ['bp-1'],
                callFrames: [{callFrameId: 'f', functionName: 'tick', location: {scriptId: '4', lineNumber: 0, columnNumber: 109}, scopeChain: []}]};

            emit(adapter, 'Debugger.paused', paused);
            expect(stops).to.have.length(1);

            // Continue, and the same breakpoint fires again at once: a helper burst, skipped.
            adapter.lastActionWasContinue = true;
            adapter.lastResumeAt = Date.now();
            sent.length = 0;
            emit(adapter, 'Debugger.paused', paused);
            expect(stops).to.have.length(1);
            expect(sent).to.include('Debugger.resume');

            // The next tick, a second later: a real stop.
            adapter.lastResumeAt = Date.now() - 1000;
            emit(adapter, 'Debugger.paused', paused);
            expect(stops).to.have.length(2);
            adapter.disposed = true;
        });

        it('anchors the repeat-hit window to Continue, so hits closer than the window still stop eventually', async function () {
            const {adapter, ws} = connectedAdapter('browser');
            const send = ws.send.bind(ws);
            adapter.ws.send = (data: string) => send(data);
            await adapter.initCdpSession();
            emit(adapter, 'Debugger.scriptParsed', {scriptId: '4', url: 'wasm://wasm/1a2b'});
            adapter.configurationDone = true;
            adapter.breakpoints.set('bp-1', {id: 1, source: {path: '/src/tick.c'}, line: 24});
            const stops: any[] = [];
            adapter.onDidSendMessage((m: any) => { if (m.event === 'stopped') stops.push(m); });
            const paused = {reason: 'other', hitBreakpoints: ['bp-1'],
                callFrames: [{callFrameId: 'f', functionName: 'tick', location: {scriptId: '4', lineNumber: 0, columnNumber: 109}, scopeChain: []}]};

            emit(adapter, 'Debugger.paused', paused);
            expect(stops).to.have.length(1);

            // Continue 90 ms ago; a hit now is still within the window and is skipped.
            const continuedAt = Date.now() - 90;
            adapter.lastActionWasContinue = true;
            adapter.lastResumeAt = continuedAt;
            emit(adapter, 'Debugger.paused', paused);
            expect(stops).to.have.length(1);
            // The auto-resume must not slide the window forward.
            expect(adapter.lastResumeAt).to.equal(continuedAt);

            // A later hit, past the window measured from Continue: a real stop,
            // even though it comes right after the auto-resumed one.
            adapter.lastResumeAt = Date.now() - 200;
            emit(adapter, 'Debugger.paused', paused);
            expect(stops).to.have.length(2);
            adapter.disposed = true;
        });

        it('still ends a Node.js session when its context is destroyed', async function () {
            const {adapter, ws} = connectedAdapter('nodejs');
            await adapter.initCdpSession();
            emit(adapter, 'Runtime.executionContextDestroyed', {executionContextId: 1});
            expect(ws.closed).to.equal(true);
            adapter.disposed = true;
        });
    });

    describe('extension-lib detection', function () {
        it('exposes the shared detector', function () {
            const bundle = findUpwards(
                'vscode-plugin/extension-lib/build/kotlin-webpack/js/productionExecutable/extension-lib.js',
            );
            if (!bundle) {
                this.skip();
                return;
            }
            const mod = require(bundle) as {
                hexanaExtensionLib: {org: {jetbrains: {hexana: {vscode: {lib: {
                    detectAttachTarget(commandLine: string, windows: boolean, executable: string | null): AttachTarget | null;
                    detectAttachTargetFromArgs(executable: string, args: string[]): AttachTarget | null;
                }}}}}};
            };
            const lib = mod.hexanaExtensionLib.org.jetbrains.hexana.vscode.lib;
            const target = lib.detectAttachTarget('/usr/local/bin/wasmtime run -g 0.0.0.0:4321 /w/app.wasm', false, null);
            expect(target).to.include({runtime: 'wasmtime', host: '127.0.0.1', port: 4321, wasmPath: '/w/app.wasm'});
            expect(lib.detectAttachTarget('node --inspect-brk=9333 server.js', false, null))
                .to.include({runtime: 'nodejs', port: 9333, needsPortDiscovery: false});
            expect(lib.detectAttachTarget('node --inspect=0 server.js', false, null))
                .to.include({runtime: 'nodejs', port: 0, needsPortDiscovery: true});
            expect(lib.detectAttachTarget('chrome --remote-debugging-port=9222', false, null))
                .to.include({runtime: 'browser', port: 9222, host: null});
            expect(lib.detectAttachTarget('"C:\\my tools\\iwasm.exe" -g=127.0.0.1:1 "C:\\my wasm\\a.wasm"', true, null))
                .to.include({runtime: 'wamr', wasmPath: 'C:\\my wasm\\a.wasm'});
            expect(lib.detectAttachTargetFromArgs('/opt/iwasm', ['-g=127.0.0.1:1', '/my wasm/a.wasm']))
                .to.include({wasmPath: '/my wasm/a.wasm'});
            expect(lib.detectAttachTarget('wasmtime run app.wasm', false, null)).to.equal(null);
        });
    });
});

function parseDap(data: string): Message {
    return JSON.parse(data.substring(data.indexOf('\r\n\r\n') + 4)) as Message;
}

function dapFrame(message: Message): Buffer {
    const json = JSON.stringify(message);
    return Buffer.from(`Content-Length: ${Buffer.byteLength(json, 'utf-8')}\r\n\r\n${json}`, 'utf-8');
}

function findUpwards(relative: string): string | undefined {
    let dir = __dirname;
    for (let i = 0; i < 10; i++) {
        const candidate = path.join(dir, relative);
        if (fs.existsSync(candidate)) return candidate;
        const parent = path.dirname(dir);
        if (parent === dir) break;
        dir = parent;
    }
    return undefined;
}

function clearOutModuleCache(): void {
    const outputDir = path.resolve(OUT) + path.sep;
    for (const key of Object.keys(require.cache)) {
        if (key.startsWith(outputDir)) delete require.cache[key];
    }
}
