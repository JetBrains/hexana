import * as fs from 'fs';
import * as http from 'http';
import * as os from 'os';
import * as path from 'path';
import {AddressInfo} from 'net';
import {expect} from 'chai';
import {installVscodeMock, VscodeMock} from '../unit/vscode-mock';

interface AttachTarget {
    runtime: string;
    host: string | null;
    port: number;
    userDataDir: string | null;
    wasmPath: string | null;
    wasmPathCandidates: string[];
    needsPortDiscovery: boolean;
}

/**
 * The installed extension (the VSIX the UI tests use), set by `run-tests.ts`
 * after `install-vsix`. These cases need its Kotlin/JS library
 * (`extension-lib.js`) for process detection, listening-port parsing and
 * DevTools page filtering, so they run against the shipped plugin rather than
 * the TypeScript-only unit build.
 */
const EXTENSION_DIR = process.env.HEXANA_INSTALLED_EXTENSION_DIR ?? '';
const OUT = path.join(EXTENSION_DIR, 'out');
const EXTENSION_LIB_BUNDLE = path.join('extension-lib', 'build', 'kotlin-webpack', 'js', 'productionExecutable', 'extension-lib.js');

/**
 * Attach endpoint resolution against the installed VSIX: the VS Code plumbing
 * around the shared Kotlin detector, with real sockets (fake DevTools
 * endpoints, this process as an OS-chosen-port target) and a mocked `vscode`.
 */
describe('wasm debugger attach (installed extension)', function () {
    let vscode: VscodeMock;

    before(function () {
        if (!EXTENSION_DIR || !fs.existsSync(path.join(EXTENSION_DIR, EXTENSION_LIB_BUNDLE))) {
            throw new Error(
                `HEXANA_INSTALLED_EXTENSION_DIR must name an installed Hexana extension with ${EXTENSION_LIB_BUNDLE}; ` +
                `got '${EXTENSION_DIR}'. run-tests.ts sets it after install-vsix.`,
            );
        }
    });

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

    describe('process listing', function () {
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

    describe('extension-lib detection', function () {
        it('exposes the shared detector', function () {
            const mod = require(path.join(EXTENSION_DIR, EXTENSION_LIB_BUNDLE)) as {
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

function clearOutModuleCache(): void {
    const outputDir = path.resolve(OUT) + path.sep;
    for (const key of Object.keys(require.cache)) {
        if (key.startsWith(outputDir)) delete require.cache[key];
    }
}
