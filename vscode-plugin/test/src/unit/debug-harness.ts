import Module = require('module');
import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import {installVscodeMock, VscodeMock} from './vscode-mock';

const REPOSITORY = path.join(__dirname, '..', '..', '..', '..', '..', '..');
const OUT = path.join(REPOSITORY, 'vscode-plugin', 'out');
const BUNDLE = path.join(REPOSITORY, 'vscode-plugin/extension-lib/build/kotlin-webpack/js/productionExecutable/extension-lib.js');

export const CHANNEL = 'Hexana Wasm Debug';

/** What Wasmtime 44 and later answer to `run --help`. The extension asks before it starts a session. */
const PROBE_ANSWER = 'case "$*" in *--help*) echo " --gdbstub"; exit 0;; esac';

/** The tests need the Kotlin library: `./gradlew :vscode-plugin:extension-lib:jsBrowserProductionWebpack`. */
export const isExtensionLibBuilt = (): boolean => fs.existsSync(BUNDLE);

/** The Kotlin library as the extension sees it. */
export const extensionLib = (): any => require(BUNDLE).hexanaExtensionLib.org.jetbrains.hexana.vscode.lib;

/** Path of a module of `debugInfo/dwarf-fixtures`, for example `broken/line-table`. */
export const fixture = (name: string): string =>
    path.join(REPOSITORY, 'debugInfo/dwarf-fixtures/test-data/wasm32', `${name}.wasm`);

/** Where the content of the code section starts. The offsets of the fixtures count from there. */
export function codeStart(file: string): number {
    const bytes = fs.readFileSync(file);
    let position = 8;
    const uleb = (): number => {
        let value = 0;
        for (let shift = 0; ; shift += 7) {
            const byte = bytes[position++];
            value |= (byte & 0x7f) << shift;
            if ((byte & 0x80) === 0) return value;
        }
    };
    while (position < bytes.length) {
        const id = bytes[position++];
        const size = uleb();
        if (id === 10) return position;
        position += size;
    }
    throw new Error(`no code section in ${file}`);
}

export interface Warning {
    message: string;
    buttons: string[];
}

/** The parts of the `vscode` API that the debug sessions use, on top of [installVscodeMock]. */
export class DebugHarness {
    readonly vscode: VscodeMock = installVscodeMock();
    readonly warnings: Warning[] = [];
    /** Lines of all output channels. */
    readonly log: string[] = [];
    /** Names of the output channels that were created, and of those that were opened. */
    readonly channels: string[] = [];
    readonly openedChannels: string[] = [];
    /** Warnings and messages of adapters in the order in which they came. */
    readonly events: string[] = [];
    /** Whether the user clicks the first button of a warning. */
    clicksButton = false;
    readonly trackerFactories: any[] = [];
    readonly adapterFactories: any[] = [];
    readonly viewProviders: any[] = [];
    readonly context = {subscriptions: [] as unknown[]};
    readonly folder: string = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-debug-test-'));

    private readonly loader = Module as unknown as {_load: (...args: unknown[]) => unknown};
    private readonly vscodeLoad = this.loader._load;

    constructor() {
        const mock = this.vscode.module as any;
        mock.window.createOutputChannel = (name: string) => {
            this.channels.push(name);
            return {
                append: (text: string) => { this.log.push(text); },
                appendLine: (line: string) => { this.log.push(line); },
                show: () => { this.openedChannels.push(name); },
                dispose: () => undefined,
            };
        };
        mock.window.showWarningMessage = async (message: string, ...items: any[]) => {
            const buttons = items.filter((item) => typeof item === 'string' || item?.title !== undefined);
            this.warnings.push({message, buttons: buttons.map((item) => item.title ?? item)});
            this.events.push('warning');
            return this.clicksButton ? buttons[0] : undefined;
        };
        mock.window.registerWebviewViewProvider = (_id: string, provider: unknown) => {
            this.viewProviders.push(provider);
            return {dispose: () => undefined};
        };
        const nothing = () => ({dispose: () => undefined});
        Object.assign(mock.debug, {
            onDidStartDebugSession: nothing,
            onDidTerminateDebugSession: nothing,
            registerDebugConfigurationProvider: nothing,
            registerDebugAdapterTrackerFactory: (_type: string, factory: unknown) => {
                this.trackerFactories.push(factory);
                return nothing();
            },
            registerDebugAdapterDescriptorFactory: (_type: string, factory: unknown) => {
                this.adapterFactories.push(factory);
                return nothing();
            },
        });
        mock.DebugAdapterInlineImplementation = class {
            constructor(readonly implementation: unknown) {}
        };
        forgetExtensionModules();
    }

    /** A compiled module of the extension. */
    load(name: string): any {
        return require(path.join(OUT, name));
    }

    /** From now on the extension connects to [target] instead of a real WebSocket. */
    connectTo(target: FakeCdpTarget): void {
        const socket = function (this: unknown): unknown { return target.connect(); };
        this.loader._load = (request: unknown, ...rest: unknown[]) => request === 'ws' ? socket : this.vscodeLoad(request, ...rest);
    }

    /** An executable shell script. It writes its pid, which `exec` keeps, unless it is only asked for its options. */
    script(name: string, ...lines: string[]): string {
        const file = path.join(this.folder, name);
        fs.writeFileSync(file, ['#!/bin/sh', PROBE_ANSWER, `echo $$ >> '${file}.pid'`, ...lines, ''].join('\n'), {mode: 0o755});
        return file;
    }

    /** The processes that ran [script]. */
    pids(script: string): number[] {
        const file = `${script}.pid`;
        return fs.existsSync(file) ? fs.readFileSync(file, 'utf-8').split('\n').filter(Boolean).map(Number) : [];
    }

    /** Ends everything that a test left. */
    dispose(): void {
        for (const file of fs.readdirSync(this.folder).filter((name) => name.endsWith('.pid'))) {
            for (const pid of this.pids(path.join(this.folder, file.slice(0, -'.pid'.length)))) {
                if (isAlive(pid)) process.kill(pid, 'SIGKILL');
            }
        }
        this.loader._load = this.vscodeLoad;
        this.vscode.restore();
        forgetExtensionModules();
        fs.rmSync(this.folder, {recursive: true, force: true});
    }
}

export function isAlive(pid: number): boolean {
    try {
        process.kill(pid, 0);
        return true;
    } catch {
        return false;
    }
}

export async function waitFor(what: string, condition: () => boolean, timeoutMs = 5000): Promise<void> {
    const end = Date.now() + timeoutMs;
    while (!condition()) {
        if (Date.now() > end) throw new Error(`Waited ${timeoutMs} ms in vain: ${what}`);
        await new Promise((resolve) => setTimeout(resolve, 10));
    }
}

/** Time for messages that must not come. */
export const letEventsPass = (): Promise<void> => new Promise((resolve) => setTimeout(resolve, 200));

/** A port that nobody listens on. */
export function freePort(): Promise<number> {
    return new Promise((resolve, reject) => {
        const server = net.createServer();
        server.once('error', reject);
        server.listen(0, '127.0.0.1', () => {
            const {port} = server.address() as net.AddressInfo;
            server.close(() => resolve(port));
        });
    });
}

/** Every paused function has this many Wasm locals. */
export const LOCALS = 8;
export const localValue = (index: number): number => 4096 + 256 * index;
export const rawLocal = (index: number): string => `$var${index} = ${localValue(index)}`;
export const rawLocals = (from = 0): string[] => Array.from({length: LOCALS - from}, (_, index) => rawLocal(from + index));

/** The value of an `int` at [address]: the byte at an address is the address modulo 251. */
export const intAt = (address: number): number =>
    [3, 2, 1, 0].reduce((value, index) => value * 256 + (address + index) % 251, 0);

/** A Node.js or browser target that runs [module]. A value says where it was read. */
export class FakeCdpTarget {
    readonly requests: Array<{method: string; params: any}> = [];
    private socket: any;
    private static readonly SCRIPT = '7';

    /** [loadsModuleAtOnce]: the module is there when the debugger connects. */
    constructor(private readonly module: string, private readonly loadsModuleAtOnce = true) {}

    /** How the target answers when it is asked for the bytes of the module. */
    moduleBytes: 'given' | 'left out' | 'refused' = 'given';

    connect(): unknown {
        const socket: any = {
            send: (data: string) => {
                const {id, method, params} = JSON.parse(data);
                this.requests.push({method, params});
                if (method === 'Debugger.enable' && this.loadsModuleAtOnce) this.parseScript();
                const isRefused = method === 'Debugger.getScriptSource' && this.moduleBytes === 'refused';
                this.receive(isRefused
                    ? {id, error: {code: -32000, message: 'No script for id'}}
                    : {id, result: this.answer(method, params)});
            },
            close: () => { setImmediate(() => socket.onclose?.()); },
        };
        this.socket = socket;
        setImmediate(() => socket.onopen());
        return socket;
    }

    count(method: string): number {
        return this.requests.filter((request) => request.method === method).length;
    }

    parseScript(): void {
        this.emit('Debugger.scriptParsed', {scriptId: FakeCdpTarget.SCRIPT, url: 'wasm://wasm/1', scriptLanguage: 'WebAssembly'});
    }

    /** The page is loaded again, with the same module. */
    navigate(): void {
        this.emit('Runtime.executionContextsCleared', {});
        this.parseScript();
    }

    /** [offset] counts from the content of the code section. */
    pause(functionName: string, offset: number, reason = 'step'): void {
        this.emit('Debugger.paused', {
            reason,
            hitBreakpoints: [],
            callFrames: [{
                callFrameId: 'frame',
                functionName,
                location: {scriptId: FakeCdpTarget.SCRIPT, lineNumber: 0, columnNumber: codeStart(this.module) + offset},
                scopeChain: [{type: 'local', object: {type: 'object', objectId: 'locals'}}],
            }],
        });
    }

    private emit(method: string, params: unknown): void {
        this.receive({method, params});
    }

    private receive(message: unknown): void {
        const socket = this.socket;
        setImmediate(() => socket.onmessage({data: JSON.stringify(message)}));
    }

    private answer(method: string, params: any): unknown {
        switch (method) {
            case 'Debugger.getScriptSource':
                if (this.moduleBytes === 'left out') return {scriptSource: ''};
                return {scriptSource: '', bytecode: fs.readFileSync(this.module).toString('base64')};
            case 'Runtime.getProperties':
                return {result: this.properties(params.objectId)};
            case 'Debugger.evaluateOnCallFrame':
                return {result: {type: 'string', value: this.memory(params.expression)}};
            case 'Debugger.setBreakpoint':
            case 'Debugger.setBreakpointByUrl':
                return {breakpointId: `breakpoint-${this.requests.length}`};
            default:
                return {};
        }
    }

    private properties(objectId: string): unknown[] {
        if (objectId !== 'locals') return [{name: 'value', value: {type: 'number', value: localValue(Number(objectId))}}];
        return Array.from({length: LOCALS}, (_, index) => ({
            name: `$var${index}`,
            value: {type: 'object', subtype: 'wasmvalue', description: 'i32', objectId: String(index)},
        }));
    }

    private memory(expression: string): string {
        const match = /new Uint8Array\(mem, ?(\d+), ?(\d+)\)/.exec(expression);
        if (!match) throw new Error(`not a read of the memory: ${expression}`);
        return Array.from({length: Number(match[2])}, (_, index) =>
            ((Number(match[1]) + index) % 251).toString(16).padStart(2, '0')).join('');
    }
}

/** VS Code's side of a debug adapter. */
export class DapClient {
    readonly messages: any[] = [];
    private seq = 1;

    constructor(readonly adapter: any, events: string[] = []) {
        adapter.onDidSendMessage((message: any) => {
            this.messages.push(message);
            events.push(message.type === 'response' ? `response ${message.command} ${message.success}` : `event ${message.event}`);
        });
    }

    /** Sends a request and returns its number. */
    send(command: string, args: unknown = {}): number {
        const seq = this.seq++;
        this.adapter.handleMessage({seq, type: 'request', command, arguments: args});
        return seq;
    }

    responses(seq: number): any[] {
        return this.messages.filter((message) => message.type === 'response' && message.request_seq === seq);
    }

    async response(seq: number, timeoutMs = 5000): Promise<any> {
        await waitFor(`a response to request ${seq}`, () => this.responses(seq).length > 0, timeoutMs);
        return this.responses(seq)[0];
    }

    request(command: string, args: unknown = {}, timeoutMs = 5000): Promise<any> {
        return this.response(this.send(command, args), timeoutMs);
    }

    async event(name: string): Promise<any> {
        const find = () => this.messages.find((message) => message.type === 'event' && message.event === name);
        await waitFor(`the event ${name}`, () => find() !== undefined);
        return find();
    }

    /** Stack frames after a stop at [offset] of the code section. */
    async framesAt(target: FakeCdpTarget, functionName: string, offset: number): Promise<any[]> {
        const stops = () => this.messages.filter((message) => message.event === 'stopped').length;
        const before = stops();
        target.pause(functionName, offset);
        await waitFor(`a stop in ${functionName}`, () => stops() > before);
        return (await this.request('stackTrace', {threadId: 1})).body.stackFrames;
    }

    /** Rows `name = value` of the first scope of a frame. */
    async variableRows(frameId: number): Promise<string[]> {
        const {scopes} = (await this.request('scopes', {frameId})).body;
        const {variables} = (await this.request('variables', {variablesReference: scopes[0].variablesReference})).body;
        return variables.map((variable: any) => `${variable.name} = ${variable.value}`);
    }

    async variablesAt(target: FakeCdpTarget, functionName: string, offset: number): Promise<string[]> {
        const frames = await this.framesAt(target, functionName, offset);
        return this.variableRows(frames[frames.length - 1].id);
    }
}

function forgetExtensionModules(): void {
    for (const key of Object.keys(require.cache)) {
        if (key.startsWith(path.resolve(OUT) + path.sep)) delete require.cache[key];
    }
}
