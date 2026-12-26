import * as childProcess from 'child_process';
import * as fs from 'fs';
import * as path from 'path';
import {VscodeMock} from './vscode-mock';

/**
 * Contract and fakes for the host side of the Hexana language server.
 *
 * The production modules are loaded with `requireLs`, typed by the interfaces below, so the tests compile before
 * the modules exist and fail at runtime until they do. The interfaces are the contract these tests pin:
 *
 *   src/languageServer/javaRuntime.ts          Java discovery and version parsing
 *   src/languageServer/fallbackReason.ts       the user-visible reason and warning texts
 *   src/languageServer/eligibility.ts          which documents may use the server
 *   src/languageServer/restartPolicy.ts        pure crash counting
 *   src/languageServer/languageServerClient.ts the per-window controller (one client, start, restart, fallback)
 *   src/languageServer/remoteDocumentSession.ts the per-editor relay between the webview and the server
 *   src/languageServer/editorRouter.ts         the seam WasmEditorProvider calls: server or built-in path
 *
 * Every test goes through the small `HexanaLanguageClient` interface (a wrapper around the vscode-languageclient
 * `LanguageClient`); the fakes below stand in for the process and the wire.
 */

export interface Disposable {
    dispose(): unknown;
}

export interface CancellationLike {
    readonly isCancellationRequested: boolean;
    onCancellationRequested(listener: () => unknown): Disposable;
}

// ---------------------------------------------------------------------------------------------------------
// javaRuntime.ts
// ---------------------------------------------------------------------------------------------------------

export type JavaDiscovery =
    | { kind: 'ok'; path: string; version: number }
    | { kind: 'notFound' }
    | { kind: 'tooOld'; path: string; version: number }
    | { kind: 'invalidJavaHome'; path: string };

/** The seams `discoverJava` uses, so tests need no real Java and no real file system. */
export interface JavaProbe {
    env: Record<string, string | undefined>;
    platform: string;
    /** Whether [file] exists and is a regular file. */
    isFile(file: string): boolean;
    /** Runs [file] with [args] without a shell. Resolves with the output even for a non-zero exit. */
    exec(file: string, args: string[]): Promise<{ stdout: string; stderr: string; exitCode: number }>;
}

export interface JavaRuntimeModule {
    /** 22: the first Java with a final FFM API. */
    MIN_JAVA_VERSION: number;
    /** `java.specification.version` from `java -XshowSettings:properties -version` output, as a major number. */
    parseJavaSpecificationVersion(output: string): number | undefined;
    /**
     * Setting, then `JAVA_HOME`, then `PATH`. An empty or blank setting counts as unset. A set but invalid setting
     * is reported, not skipped. The probe command line is `-XshowSettings:properties -version`.
     */
    discoverJava(javaHomeSetting: string, probe: JavaProbe): Promise<JavaDiscovery>;
}

// ---------------------------------------------------------------------------------------------------------
// fallbackReason.ts
// ---------------------------------------------------------------------------------------------------------

export type FallbackCause =
    | JavaDiscovery
    | { kind: 'serverFilesMissing' }
    | { kind: 'exitedDuringStart'; exitCode?: number }
    | { kind: 'initializeTimeout' }
    | { kind: 'protocolMismatch' }
    | { kind: 'crashLoop' };

export interface FallbackReasonModule {
    /** The bare reason shown to the user: no trailing period; [place] is empty locally. Only Java reasons carry it. */
    fallbackReason(cause: FallbackCause, place: string): string;
    /** `''` locally, `' on <hostname> (<remoteName>)'` when [remoteName] is set. */
    remotePlace(remoteName: string | undefined, hostname: string): string;
    /** The warning text: `Hexana language server is unavailable: <reason>. Files open in the built-in viewer.` */
    unavailableWarning(reason: string): string;
    /** The badge tooltip when the server was unavailable: `The Hexana language server is unavailable: <reason>.` */
    fallbackTooltip(reason: string): string;
    /** The badge tooltip when the user chose the built-in viewer. */
    ON_REQUEST_TOOLTIP: string;
    /** The crash-loop warning text. */
    CRASH_LOOP_WARNING: string;
}

// ---------------------------------------------------------------------------------------------------------
// eligibility.ts and restartPolicy.ts
// ---------------------------------------------------------------------------------------------------------

export interface UriLike {
    scheme: string;
    fsPath: string;
    path?: string;
    query?: string;
    toString(): string;
}

export interface EligibilityModule {
    isLanguageServerEligible(input: { enabled: boolean; uri: UriLike }): boolean;
}

export interface RestartPolicyModule {
    /** Three closes within the window stop the restarts. */
    MAX_CLOSES: number;
    /** Three minutes. */
    CLOSE_WINDOW_MS: number;
    /**
     * Records a close at [now] (milliseconds) after the closes in [history]. `restart` is false when this is the
     * third close within the window. The returned history holds only the closes still inside the window.
     */
    recordClose(history: readonly number[], now: number): { restart: boolean; history: number[] };
}

// ---------------------------------------------------------------------------------------------------------
// languageServerClient.ts
// ---------------------------------------------------------------------------------------------------------

export type ClientState = 'stopped' | 'starting' | 'running';

/** What the controller needs of vscode-languageclient's `LanguageClient`. */
export interface HexanaLanguageClient {
    readonly state: ClientState;
    /** Spawns the server and completes `initialize`. Rejects with a [ServerStartError] when the server cannot start. */
    start(): Promise<void>;
    stop(): Promise<void>;
    sendRequest<R>(method: string, params?: unknown, token?: CancellationLike): Promise<R>;
    sendNotification(method: string, params?: unknown): Promise<void>;
    onNotification(method: string, handler: (params: any) => void): Disposable;
    onDidChangeState(listener: (change: { oldState: ClientState; newState: ClientState }) => void): Disposable;
}

/** Rejection of `start()`: the process exited before `initialize` completed, or the versions differ. */
export type ServerStartError = Error & { kind: 'exited' | 'protocolMismatch'; exitCode?: number };

export function startError(kind: 'exited' | 'protocolMismatch', exitCode?: number): ServerStartError {
    return Object.assign(new Error(`server start failed: ${kind}`), {kind, exitCode});
}

/** An application error as vscode-jsonrpc delivers it: code -32803 and `data {kind, message}`. */
export type RequestFailure = Error & { code: number; data?: { kind: string; message: string } };

export function requestFailure(kind: string, message: string): RequestFailure {
    return Object.assign(new Error(message), {code: -32803, data: {kind, message}});
}

export interface LaunchSpec {
    command: string;
    args: string[];
}

export interface ClientFactoryOptions {
    launch: LaunchSpec;
    /** The client calls this when the server connection closes unexpectedly; it restarts the client on `'restart'`. */
    onServerClosed(): 'restart' | 'doNotRestart';
    /** Output-channel line. */
    log(line: string): void;
}

export interface ControllerDeps {
    extensionPath: string;
    extensionVersion: string;
    discoverJava(): Promise<JavaDiscovery>;
    /** Whether `<extension>/server/lib` holds the server. */
    serverFilesPresent(): boolean;
    createClient(options: ClientFactoryOptions): HexanaLanguageClient;
    /** 20 s in production. */
    initializeTimeoutMs?: number;
    now?(): number;
    place?(): string;
}

export type HostState = 'idle' | 'starting' | 'running' | 'restarting' | 'terminal' | 'unavailable';

export type EnsureOutcome = { ok: true } | { ok: false; reason: string };

/** The per-window controller, the only thing sessions and the router know about the server. */
export interface LanguageServerHost {
    readonly state: HostState;
    /** True when the client is `Running`. */
    readonly isRunning: boolean;
    /**
     * Starts the server on first use. Failure shows the warning once per window and returns the bare reason.
     * After a crash loop it returns a crash reason until `restart()`.
     */
    ensureServer(): Promise<EnsureOutcome>;
    request<R>(method: string, params?: unknown, token?: CancellationLike): Promise<R>;
    notify(method: string, params?: unknown): Promise<void>;
    onNotification(method: string, handler: (params: any) => void): Disposable;
    /** The server went down unexpectedly (`final: false`: restarting) or was stopped for good (`final: true`). */
    onDidStop(listener: (event: { final: boolean }) => void): Disposable;
    /** The client is `Running` again after an `onDidStop` (automatic restart or the restart command). */
    onDidRestart(listener: () => void): Disposable;
    /** The restart command: stops (if running) and starts the server, from any state. Fires `onDidStop {final:false}`. */
    restart(): Promise<void>;
    /** Appends a line to the `Hexana Language Server` output channel. */
    log(line: string): void;
    /** Reveals the output channel. */
    showLog(): void;
    dispose(): Promise<void>;
}

export interface ClientModule {
    createLanguageServerController(deps: ControllerDeps): LanguageServerHost;
    /** Registers `hexana.languageServer.restart`, which calls `host.restart()`. */
    registerRestartCommand(host: LanguageServerHost): Disposable;
    RESTART_COMMAND: 'hexana.languageServer.restart';
}

// ---------------------------------------------------------------------------------------------------------
// remoteDocumentSession.ts and editorRouter.ts
// ---------------------------------------------------------------------------------------------------------

export type Posted = Record<string, any>;

export interface WebviewLike {
    postMessage(message: Posted): PromiseLike<boolean> | boolean;
}

export type SessionOpenOutcome =
    | { kind: 'serving' }
    | { kind: 'unavailable'; reason: string }
    | { kind: 'openFailed'; error: { kind: string; message: string } };

export interface SessionAnalytics {
    readPrefix(uri: UriLike, length: number): Promise<Uint8Array>;
    captureOpened(fileName: string, prefix: Uint8Array, fileSize: number): void;
}

export interface SessionOptions {
    host: LanguageServerHost;
    webview: WebviewLike;
    uri: UriLike;
    fileName: string;
    analytics?: SessionAnalytics;
}

export interface RemoteDocumentSession {
    /**
     * Posts `remote-status {phase: 'starting'}` (only when the host is not running), starts the server, posts
     * `remote-status {phase: 'opening'}`, sends `hexana/open` and posts `load-remote`. On a failed `hexana/open` it
     * posts `remote-open-failed` instead. An unavailable server posts nothing after `starting`.
     */
    open(): Promise<SessionOpenOutcome>;
    /** Handles a webview message; true when the session consumed it. Anything it does not own returns false. */
    handleMessage(message: Posted): Promise<boolean>;
    /** Cancels in-flight requests, sends `hexana/close`, and stops posting. */
    dispose(): Promise<void>;
}

export interface SessionModule {
    createRemoteDocumentSession(options: SessionOptions): RemoteDocumentSession;
    /** The `remote-request` methods the host relays; every other method is refused. */
    REMOTE_REQUEST_METHODS: readonly string[];
}

export interface PanelLike {
    webview: WebviewLike;
}

export interface RouterDeps {
    isEnabled(): boolean;
    /** Creates the per-window controller. Called at most once, and only for an eligible open with the setting on. */
    createHost(): LanguageServerHost;
    /**
     * The current open path: reads the head, builds the usual `load-wasm` payload and posts it to the panel's webview.
     * [fallback] is passed only when the setting is on and the server was not used for a file that could use it;
     * the payload then carries `languageServerFallback: fallback`. It is `undefined` in every other case.
     */
    loadBuiltin(panel: PanelLike, uri: UriLike, fallback?: { reason: string }): Promise<void>;
    analytics?: SessionAnalytics;
}

export interface EditorRouter {
    /** The editor's webview is ready: serve it through the language server or through `loadBuiltin`. */
    openEditor(panel: PanelLike, uri: UriLike, fileName: string): Promise<{ mode: 'server' | 'builtin' }>;
    /** A webview message; true when the router consumed it (server-mode protocol, `remote-open-builtin`). */
    handleMessage(panel: PanelLike, message: Posted): Promise<boolean>;
    /** The panel was disposed. */
    closeEditor(panel: PanelLike): Promise<void>;
    dispose(): Promise<void>;
}

export interface RouterModule {
    createEditorRouter(deps: RouterDeps): EditorRouter;
}

// ---------------------------------------------------------------------------------------------------------
// Loading
// ---------------------------------------------------------------------------------------------------------

/** Loads `src/languageServer/<name>` from the compiled unit output; throws `Cannot find module` until it exists. */
export function requireLs<T>(name: string): T {
    return require(path.join(__dirname, '..', '..', '..', 'src', 'languageServer', name)) as T;
}

export const javaRuntime = (): JavaRuntimeModule => requireLs<JavaRuntimeModule>('javaRuntime');
export const fallbackReasons = (): FallbackReasonModule => requireLs<FallbackReasonModule>('fallbackReason');
export const eligibility = (): EligibilityModule => requireLs<EligibilityModule>('eligibility');
export const restartPolicy = (): RestartPolicyModule => requireLs<RestartPolicyModule>('restartPolicy');
export const clientModule = (): ClientModule => requireLs<ClientModule>('languageServerClient');
export const sessionModule = (): SessionModule => requireLs<SessionModule>('remoteDocumentSession');
export const routerModule = (): RouterModule => requireLs<RouterModule>('editorRouter');

/** Drops every cached production module of the language server, so a test starts from a fresh load. */
export function clearLsModuleCache(): void {
    const marker = `${path.sep}languageServer${path.sep}`;
    for (const key of Object.keys(require.cache)) {
        if (key.includes(marker)) {
            delete require.cache[key];
        }
    }
}

/** Lets pending promise callbacks and zero-delay timers run. */
export async function settle(rounds = 5): Promise<void> {
    for (let round = 0; round < rounds; round++) {
        await new Promise<void>((resolve) => setImmediate(resolve));
    }
}

// ---------------------------------------------------------------------------------------------------------
// Fakes
// ---------------------------------------------------------------------------------------------------------

/** A webview that records what the host posts. */
export class FakeWebview implements WebviewLike {
    public readonly posted: Posted[] = [];

    public postMessage(message: Posted): Promise<boolean> {
        this.posted.push(message);
        return Promise.resolve(true);
    }

    public ofType(type: string): Posted[] {
        return this.posted.filter((message) => message.type === type);
    }

    public types(): string[] {
        return this.posted.map((message) => message.type as string);
    }

    /** Resolves with the next posted message of [type] after the ones already seen, or rejects after [timeoutMs]. */
    public async waitFor(type: string, count = 1, timeoutMs = 2000): Promise<Posted> {
        const deadline = Date.now() + timeoutMs;
        while (this.ofType(type).length < count) {
            if (Date.now() > deadline) {
                throw new Error(`Timed out waiting for ${count} x '${type}'; posted: ${this.types().join(', ')}`);
            }
            await settle(1);
        }
        return this.ofType(type)[count - 1];
    }
}

export interface FakePlaceholder {
    id: string;
    title: string;
    kind: 'table' | 'group' | 'provider' | 'remainder';
    priority: 'High' | 'Medium' | 'Low';
    providerIndex: number;
    indexInProvider: number;
}

/** The document the fake server serves: [size] bytes where byte i is `i % 251`. */
export interface FakeModel {
    size: number;
    formatLabel: string;
    /** `format.structureTab` of `hexana/open`: true only for core Wasm and component files. */
    structureTab?: boolean;
    placeholders: FakePlaceholder[];
    /** placeholder id -> resolved tabs; a missing entry resolves to nothing. */
    tabs: Record<string, Array<{ id: string; title: string; rowCount: number }>>;
}

export function defaultModel(): FakeModel {
    return {
        size: 4096,
        formatLabel: 'ELF 64-bit',
        placeholders: [
            {id: '0:Segments', title: 'Segments', kind: 'table', priority: 'High', providerIndex: 0, indexInProvider: 0},
            {id: '0:Symbols', title: 'Symbols', kind: 'table', priority: 'Medium', providerIndex: 0, indexInProvider: 1},
        ],
        tabs: {
            '0:Segments': [{id: '0:Segments', title: 'Segments', rowCount: 2}],
            '0:Symbols': [{id: '0:Symbols', title: 'Symbols', rowCount: 3}],
        },
    };
}

/** Byte [offset] of the fake document. */
export function fakeByte(offset: number): number {
    return offset % 251;
}

interface PendingHold {
    method: string;
    release(): void;
}

/**
 * An in-memory Hexana language server: it answers the `hexana/*` requests for the documents it opened and
 * forgets them all when it restarts, as the real process does.
 */
export class FakeServer {
    /** Every request and notification received, in order. */
    public readonly received: Array<{ method: string; params: any }> = [];
    public readonly closedDocIds: string[] = [];
    /** Methods whose request was cancelled by the client while it was held or in flight. */
    public readonly cancelled: string[] = [];
    private readonly docs = new Map<string, { path: string }>();
    private nextDoc = 1;
    private readonly failures = new Map<string, Array<{ kind: string; message: string }>>();
    private readonly rawFailures = new Map<string, Error[]>();
    private readonly held = new Map<string, PendingHold[]>();
    private holdMethods = new Set<string>();
    private readonly notificationHandlers = new Map<string, Array<(params: any) => void>>();

    constructor(public model: FakeModel = defaultModel()) {}

    /** Makes the next [method] request fail with an application error. */
    public failNext(method: string, kind: string, message: string): void {
        const queue = this.failures.get(method) ?? [];
        queue.push({kind, message});
        this.failures.set(method, queue);
    }

    /** Makes the next [method] request fail with [error] as it is, for failures that are not application errors. */
    public failNextWith(method: string, error: Error): void {
        const queue = this.rawFailures.get(method) ?? [];
        queue.push(error);
        this.rawFailures.set(method, queue);
    }

    /** Requests for [method] stay pending until `releaseHeld` or a cancellation. */
    public hold(method: string): void {
        this.holdMethods.add(method);
    }

    public releaseHeld(method: string): void {
        this.holdMethods.delete(method);
        for (const pending of this.held.get(method) ?? []) {
            pending.release();
        }
        this.held.delete(method);
    }

    public requestsFor(method: string): any[] {
        return this.received.filter((entry) => entry.method === method).map((entry) => entry.params);
    }

    public openDocIds(): string[] {
        return [...this.docs.keys()];
    }

    public onNotification(method: string, handler: (params: any) => void): Disposable {
        const handlers = this.notificationHandlers.get(method) ?? [];
        handlers.push(handler);
        this.notificationHandlers.set(method, handlers);
        return {dispose: () => { this.notificationHandlers.set(method, handlers.filter((h) => h !== handler)); }};
    }

    /** A server-to-client notification. */
    public notify(method: string, params: unknown): void {
        for (const handler of this.notificationHandlers.get(method) ?? []) {
            handler(params);
        }
    }

    /** The process died: every document is gone. */
    public reset(): void {
        this.docs.clear();
        for (const pendings of this.held.values()) {
            pendings.forEach((pending) => pending.release());
        }
        this.held.clear();
        this.holdMethods = new Set();
    }

    public async handle(method: string, params: any, token?: CancellationLike): Promise<any> {
        this.received.push({method, params});
        const raw = this.rawFailures.get(method)?.shift();
        if (raw) {
            throw raw;
        }
        const failure = this.failures.get(method)?.shift();
        if (failure) {
            throw requestFailure(failure.kind, failure.message);
        }
        if (this.holdMethods.has(method)) {
            await new Promise<void>((resolve, reject) => {
                const pending: PendingHold = {method, release: resolve};
                this.held.set(method, [...(this.held.get(method) ?? []), pending]);
                token?.onCancellationRequested(() => {
                    this.cancelled.push(method);
                    reject(Object.assign(new Error('Request cancelled'), {code: -32800}));
                });
            });
        }
        return this.dispatch(method, params);
    }

    private doc(params: any): void {
        if (!this.docs.has(params?.docId)) {
            throw requestFailure('documentNotFound', `Unknown document ${params?.docId}`);
        }
    }

    private dispatch(method: string, params: any): unknown {
        switch (method) {
            case 'hexana/open': {
                const docId = `d${this.nextDoc++}`;
                this.docs.set(docId, {path: params.path});
                return {
                    docId,
                    fileName: path.basename(params.path),
                    fileSize: this.model.size,
                    format: {label: this.model.formatLabel, structureTab: this.model.structureTab ?? false},
                };
            }
            case 'hexana/close':
                this.doc(params);
                this.docs.delete(params.docId);
                this.closedDocIds.push(params.docId);
                return null;
            case 'hexana/readRange': {
                this.doc(params);
                if (params.offset >= this.model.size) {
                    throw requestFailure('outOfRange', 'offset past the end of the file');
                }
                const length = Math.min(params.length, this.model.size - params.offset);
                const bytes = Buffer.alloc(length);
                for (let i = 0; i < length; i++) {
                    bytes[i] = fakeByte(params.offset + i);
                }
                return {offset: params.offset, data: bytes.toString('base64')};
            }
            case 'hexana/search':
                this.doc(params);
                return {offset: params.reverse ? -1 : params.from + 1};
            case 'hexana/structure':
                this.doc(params);
                return {coverage: {kind: 'whole'}, structureRanges: [], structureRangesTruncated: false};
            case 'hexana/tabs':
                this.doc(params);
                return {placeholders: this.model.placeholders};
            case 'hexana/tab': {
                this.doc(params);
                return {tabs: this.model.tabs[params.placeholderId] ?? []};
            }
            case 'hexana/tableRows': {
                this.doc(params);
                const tab = Object.values(this.model.tabs).flat().find((candidate) => candidate.id === params.tabId);
                if (!tab) {
                    throw requestFailure('tabNotFound', `Unknown tab ${params.tabId}`);
                }
                const count = Math.min(params.count, Math.max(0, tab.rowCount - params.from));
                return {
                    tabId: tab.id,
                    rowCount: tab.rowCount,
                    rows: Array.from({length: count}, (_, i) => ({cells: [{text: `row ${params.from + i}`}], filterMask: 0})),
                };
            }
            default:
                throw Object.assign(new Error(`Unhandled request ${method}`), {code: -32601});
        }
    }
}

/** How a [FakeLanguageClient] behaves when started. */
export interface FakeClientScript {
    startBehavior?: 'ok' | 'exit' | 'protocolMismatch' | 'hang';
    exitCode?: number;
}

/** A `HexanaLanguageClient` over a [FakeServer]. `crash()` plays the process dying. */
export class FakeLanguageClient implements HexanaLanguageClient {
    public state: ClientState = 'stopped';
    public startCalls = 0;
    public stopCalls = 0;
    private readonly stateListeners: Array<(change: { oldState: ClientState; newState: ClientState }) => void> = [];

    constructor(
        public readonly options: ClientFactoryOptions,
        public readonly server: FakeServer,
        public readonly script: FakeClientScript = {},
    ) {}

    private setState(newState: ClientState): void {
        const oldState = this.state;
        this.state = newState;
        for (const listener of [...this.stateListeners]) {
            listener({oldState, newState});
        }
    }

    public async start(): Promise<void> {
        this.startCalls++;
        this.setState('starting');
        const behavior = this.script.startBehavior ?? 'ok';
        if (behavior === 'hang') {
            return new Promise<void>(() => undefined);
        }
        await settle(1);
        if (behavior === 'exit') {
            this.setState('stopped');
            throw startError('exited', this.script.exitCode ?? 1);
        }
        if (behavior === 'protocolMismatch') {
            this.setState('stopped');
            throw startError('protocolMismatch');
        }
        this.setState('running');
    }

    public async stop(): Promise<void> {
        this.stopCalls++;
        this.server.reset();
        this.setState('stopped');
    }

    /** The server process dies. The client restarts itself when the controller's close handler says so. */
    public crash(): void {
        if (this.state === 'stopped') {
            return;
        }
        this.server.reset();
        this.setState('stopped');
        if (this.options.onServerClosed() === 'restart') {
            void this.start();
        }
    }

    public async sendRequest<R>(method: string, params?: unknown, token?: CancellationLike): Promise<R> {
        if (this.state !== 'running') {
            throw Object.assign(new Error('Connection is closed.'), {code: -32097});
        }
        return this.server.handle(method, params, token) as Promise<R>;
    }

    public async sendNotification(method: string, params?: unknown): Promise<void> {
        if (this.state !== 'running') {
            return;
        }
        await this.server.handle(method, params).catch(() => undefined);
    }

    public onNotification(method: string, handler: (params: any) => void): Disposable {
        return this.server.onNotification(method, handler);
    }

    public onDidChangeState(listener: (change: { oldState: ClientState; newState: ClientState }) => void): Disposable {
        this.stateListeners.push(listener);
        return {dispose: () => { this.stateListeners.splice(this.stateListeners.indexOf(listener), 1); }};
    }
}

export interface Harness {
    host: LanguageServerHost;
    /** Every client the controller created, in order. The latest is the live one. */
    clients: FakeLanguageClient[];
    server: FakeServer;
    clock: { now: number };
    deps: ControllerDeps;
    script: FakeClientScript;
    java: { result: JavaDiscovery };
    files: { present: boolean };
    place: { text: string };
    /** Options of the most recent `createClient` call. */
    launches: LaunchSpec[];
    client(): FakeLanguageClient;
}

export interface HarnessOptions {
    script?: FakeClientScript;
    model?: FakeModel;
    initializeTimeoutMs?: number;
}

/**
 * The production controller over fake clients. One [FakeServer] backs every client the controller creates, so
 * documents survive a client swap but not a crash (the fake client resets the server when it dies).
 */
export function makeHarness(options: HarnessOptions = {}): Harness {
    const clients: FakeLanguageClient[] = [];
    const server = new FakeServer(options.model ?? defaultModel());
    const clock = {now: 1_000_000};
    const script: FakeClientScript = options.script ?? {};
    const java: { result: JavaDiscovery } = {result: {kind: 'ok', path: '/jdk/bin/java', version: 25}};
    const files = {present: true};
    const place = {text: ''};
    const launches: LaunchSpec[] = [];
    const deps: ControllerDeps = {
        extensionPath: path.join(path.sep, 'ext'),
        extensionVersion: '1.2.3',
        discoverJava: async () => java.result,
        serverFilesPresent: () => files.present,
        createClient: (clientOptions) => {
            launches.push(clientOptions.launch);
            const client = new FakeLanguageClient(clientOptions, server, script);
            clients.push(client);
            return client;
        },
        initializeTimeoutMs: options.initializeTimeoutMs ?? 20_000,
        now: () => clock.now,
        place: () => place.text,
    };
    return {
        host: clientModule().createLanguageServerController(deps),
        clients,
        server,
        clock,
        deps,
        script,
        java,
        files,
        place,
        launches,
        client: () => clients[clients.length - 1],
    };
}

/** How many times a server was started, across every client the controller created. */
export function totalStarts(harness: Harness): number {
    return harness.clients.reduce((sum, client) => sum + client.startCalls, 0);
}

/** A `file:` URI for a test path. */
export function fileUri(fsPath: string): UriLike {
    return {scheme: 'file', fsPath, path: fsPath, query: '', toString: () => `file://${fsPath}`};
}

/** The channel the controller logs to. */
export function logChannel(vscode: VscodeMock): { lines: string[]; shown: number } | undefined {
    return vscode.outputChannels.get('Hexana Language Server');
}

/** The `load-wasm` keys the built-in open path posts for a plain file today (WasmEditorProvider.resolveCustomEditor). */
export const BUILTIN_LOAD_WASM_KEYS = [
    'type',
    'fileName',
    'filePath',
    'data',
    'fileSize',
    'wasmRuntime',
    'showSemanticHighlighting',
    'featureCatalogJson',
    'runtimeTargetsJson',
    'fileAssociationsJson',
    'fileAssociationKey',
    'providerScripts',
    'providerScriptsUntrusted',
];

/** A stand-in for the provider's open path: posts a `load-wasm` with the pinned keys (and the fallback when given). */
export function builtinLoader(calls: Array<{ uri: UriLike; fallback?: { reason: string } }>): RouterDeps['loadBuiltin'] {
    return async (panel, uri, fallback) => {
        calls.push({uri, fallback});
        const message: Posted = {};
        for (const key of BUILTIN_LOAD_WASM_KEYS) {
            message[key] = key === 'type' ? 'load-wasm' : key === 'fileName' || key === 'filePath' ? uri.fsPath : undefined;
        }
        if (fallback) {
            message.languageServerFallback = fallback;
        }
        await panel.webview.postMessage(message);
    };
}

// ---------------------------------------------------------------------------------------------------------
// The real server
// ---------------------------------------------------------------------------------------------------------

/** `vscode-plugin/`: the first directory up from here whose package.json is the Hexana extension. */
export function extensionDir(): string {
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

export function realProbe(): JavaProbe {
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

/**
 * The gate of a suite that runs the real server: [load] loads the production modules; a missing prerequisite skips the
 * suite and says why, or fails it under `HEXANA_REQUIRE_LSP_TESTS=1`.
 */
export function requireRealServer(context: Mocha.Context, suite: string, proof: string, load: () => void): void {
    const problems: string[] = [];
    try {
        load();
    } catch (error) {
        problems.push(`the production modules did not load (${(error as Error).message.split('\n')[0]})`);
    }
    if (!process.env.HEXANA_TEST_JAVA_HOME) {
        problems.push('HEXANA_TEST_JAVA_HOME is not set (a Java 22 or later home)');
    }
    const serverLib = path.join(extensionDir(), 'server', 'lib');
    if (!fs.existsSync(serverLib)) {
        problems.push(`${serverLib} does not exist (run :vscode-plugin:assembleExtensionAssets)`);
    }
    if (problems.length > 0) {
        const text = `${proof} cannot run: ${problems.join('; ')}`;
        if (process.env.HEXANA_REQUIRE_LSP_TESTS === '1') {
            throw new Error(`${text}. HEXANA_REQUIRE_LSP_TESTS=1 makes this a failure.`);
        }
        console.log(`[${suite}] SKIPPED: ${text}`);
        context.skip();
    }
}
