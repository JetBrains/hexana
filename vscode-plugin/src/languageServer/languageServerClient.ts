import * as path from "path";
import * as vscode from "vscode";
import { CRASH_LOOP_WARNING, FallbackCause, fallbackReason, unavailableWarning } from "./fallbackReason";
import { JavaDiscovery } from "./javaRuntime";
import { recordClose } from "./restartPolicy";

/** The `hexana.languageServer.restart` command. */
export const RESTART_COMMAND = "hexana.languageServer.restart";

/** Name of the output channel the server and the host log to. */
export const OUTPUT_CHANNEL_NAME = "Hexana Language Server";

/** The protocol version this extension speaks; the server answers a different one with an error. */
export const PROTOCOL_VERSION = 2;

const DEFAULT_INITIALIZE_TIMEOUT_MS = 20_000;

export interface Disposable {
    dispose(): unknown;
}

export interface CancellationLike {
    readonly isCancellationRequested: boolean;
    onCancellationRequested(listener: () => unknown): Disposable;
}

export type ClientState = "stopped" | "starting" | "running";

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
export type ServerStartError = Error & { kind: "exited" | "protocolMismatch"; exitCode?: number };

export interface LaunchSpec {
    command: string;
    args: string[];
}

export interface ClientFactoryOptions {
    launch: LaunchSpec;
    /** The client calls this when the server connection closes unexpectedly; it restarts the client on `'restart'`. */
    onServerClosed(): "restart" | "doNotRestart";
    /** Output-channel line. */
    log(line: string): void;
    /** The Java major version of [launch], for the first log line. */
    javaVersion?: number;
    /** The extension version, which is also the server version (the server is bundled). */
    serverVersion?: string;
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
    /** `''` locally, `' on <host> (<remote>)'` in a remote window. */
    place?(): string;
}

export type HostState = "idle" | "starting" | "running" | "restarting" | "terminal" | "unavailable";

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

/** The java command line that starts the bundled server. */
export function serverLaunch(java: string, extensionPath: string, extensionVersion: string): LaunchSpec {
    return {
        command: java,
        args: [
            "-XX:+UseSerialGC",
            "-XX:MaxRAMPercentage=25",
            "-XX:+ExitOnOutOfMemoryError",
            `-Dhexana.version=${extensionVersion}`,
            "-cp",
            path.join(extensionPath, "server", "lib", "*"),
            "org.jetbrains.hexana.lsp.MainKt",
            "--stdio",
        ],
    };
}

class Listeners<T> {
    private readonly listeners = new Set<(event: T) => void>();

    public add(listener: (event: T) => void): Disposable {
        this.listeners.add(listener);
        return { dispose: () => this.listeners.delete(listener) };
    }

    public fire(event: T): void {
        for (const listener of [...this.listeners]) {
            listener(event);
        }
    }
}

class LanguageServerController implements LanguageServerHost {
    public state: HostState = "idle";
    private client: HexanaLanguageClient | undefined;
    private clientSubscriptions: Disposable[] = [];
    private startPromise: Promise<EnsureOutcome> | undefined;
    private closes: number[] = [];
    /** Set between an unexpected close that asked for a restart and the client running (or failing) again. */
    private awaitingAutoRestart = false;
    private unavailableWarned = false;
    private crashLoopWarned = false;
    private disposed = false;
    private channel: vscode.OutputChannel | undefined;
    private readonly notificationHandlers = new Map<string, Set<(params: any) => void>>();
    private readonly stopListeners = new Listeners<{ final: boolean }>();
    private readonly restartListeners = new Listeners<void>();

    constructor(private readonly deps: ControllerDeps) {}

    public get isRunning(): boolean {
        return this.state === "running" && this.client?.state === "running";
    }

    public async ensureServer(): Promise<EnsureOutcome> {
        if (this.isRunning) return { ok: true };
        if (this.state === "terminal") return { ok: false, reason: fallbackReason({ kind: "crashLoop" }, "") };
        if (this.awaitingAutoRestart) return this.waitForAutoRestart();
        if (!this.startPromise) {
            this.startPromise = this.startServer().finally(() => {
                this.startPromise = undefined;
            });
        }
        return this.startPromise;
    }

    /** Resolves when the automatic restart in progress ends: running again, or stopped for good. */
    private waitForAutoRestart(): Promise<EnsureOutcome> {
        return new Promise((resolve) => {
            const subscriptions: Disposable[] = [];
            const done = (outcome: EnsureOutcome): void => {
                subscriptions.forEach((subscription) => subscription.dispose());
                resolve(outcome);
            };
            subscriptions.push(
                this.restartListeners.add(() => done({ ok: true })),
                this.stopListeners.add((event) => {
                    if (event.final) done({ ok: false, reason: fallbackReason({ kind: "crashLoop" }, "") });
                }),
            );
        });
    }

    public async request<R>(method: string, params?: unknown, token?: CancellationLike): Promise<R> {
        const client = this.client;
        if (!client || client.state !== "running") {
            throw Object.assign(new Error("The Hexana language server is not running."), { code: -32097 });
        }
        return client.sendRequest<R>(method, params, token);
    }

    public async notify(method: string, params?: unknown): Promise<void> {
        const client = this.client;
        if (client && client.state === "running") {
            await client.sendNotification(method, params);
        }
    }

    public onNotification(method: string, handler: (params: any) => void): Disposable {
        let handlers = this.notificationHandlers.get(method);
        if (!handlers) {
            handlers = new Set();
            this.notificationHandlers.set(method, handlers);
            if (this.client) {
                this.clientSubscriptions.push(this.dispatchOn(this.client, method));
            }
        }
        handlers.add(handler);
        return { dispose: () => handlers!.delete(handler) };
    }

    public onDidStop(listener: (event: { final: boolean }) => void): Disposable {
        return this.stopListeners.add(listener);
    }

    public onDidRestart(listener: () => void): Disposable {
        return this.restartListeners.add(() => listener());
    }

    public async restart(): Promise<void> {
        this.closes = [];
        this.awaitingAutoRestart = false;
        this.state = "restarting";
        this.stopListeners.fire({ final: false });
        await this.stopClient();
        if (this.startPromise) await this.startPromise;
        const outcome = await this.ensureServer();
        if (outcome.ok) {
            this.restartListeners.fire();
        } else {
            this.stopListeners.fire({ final: true });
        }
    }

    public log(line: string): void {
        if (!this.channel) {
            this.channel = vscode.window.createOutputChannel(OUTPUT_CHANNEL_NAME);
        }
        this.channel.appendLine(line);
    }

    public showLog(): void {
        if (!this.channel) {
            this.channel = vscode.window.createOutputChannel(OUTPUT_CHANNEL_NAME);
        }
        this.channel.show(true);
    }

    public async dispose(): Promise<void> {
        this.disposed = true;
        this.awaitingAutoRestart = false;
        await this.stopClient();
        this.state = "idle";
    }

    private async stopClient(): Promise<void> {
        const client = this.client;
        this.client = undefined;
        this.clientSubscriptions.forEach((subscription) => subscription.dispose());
        this.clientSubscriptions = [];
        if (client && client.state !== "stopped") {
            try {
                await client.stop();
            } catch (error) {
                this.log(`Stopping the server failed: ${String(error)}`);
            }
        }
    }

    private dispatchOn(client: HexanaLanguageClient, method: string): Disposable {
        return client.onNotification(method, (params) => {
            for (const handler of [...(this.notificationHandlers.get(method) ?? [])]) {
                handler(params);
            }
        });
    }

    private async startServer(): Promise<EnsureOutcome> {
        if (this.disposed) return { ok: false, reason: "the extension is shutting down" };
        this.state = "starting";
        const java = await this.deps.discoverJava();
        if (java.kind !== "ok") return this.fail(java);
        if (!this.deps.serverFilesPresent()) return this.fail({ kind: "serverFilesMissing" });

        const client = this.deps.createClient({
            launch: serverLaunch(java.path, this.deps.extensionPath, this.deps.extensionVersion),
            onServerClosed: () => this.onServerClosed(),
            log: (line) => this.log(line),
            javaVersion: java.version,
            serverVersion: this.deps.extensionVersion,
        });
        this.client = client;
        this.clientSubscriptions = [
            client.onDidChangeState((change) => this.onClientState(change)),
            ...[...this.notificationHandlers.keys()].map((method) => this.dispatchOn(client, method)),
        ];

        const timeoutMs = this.deps.initializeTimeoutMs ?? DEFAULT_INITIALIZE_TIMEOUT_MS;
        let timer: ReturnType<typeof setTimeout> | undefined;
        const timedOut = new Promise<"timeout">((resolve) => {
            timer = setTimeout(() => resolve("timeout"), timeoutMs);
        });
        try {
            const result = await Promise.race([client.start().then(() => "started" as const), timedOut]);
            if (result === "timeout") {
                await this.stopClient();
                return this.fail({ kind: "initializeTimeout" });
            }
        } catch (error) {
            await this.stopClient();
            const startError = error as Partial<ServerStartError>;
            if (startError.kind === "protocolMismatch") return this.fail({ kind: "protocolMismatch" });
            return this.fail({ kind: "exitedDuringStart", exitCode: startError.exitCode });
        } finally {
            if (timer) clearTimeout(timer);
        }
        if (this.disposed) {
            await this.stopClient();
            return { ok: false, reason: "the extension is shutting down" };
        }
        this.state = "running";
        return { ok: true };
    }

    private fail(cause: FallbackCause): EnsureOutcome {
        const reason = fallbackReason(cause, this.deps.place?.() ?? "");
        this.state = "unavailable";
        this.log(`The language server is unavailable: ${reason}`);
        if (!this.unavailableWarned) {
            this.unavailableWarned = true;
            void this.showUnavailableWarning(reason);
        }
        return { ok: false, reason };
    }

    private async showUnavailableWarning(reason: string): Promise<void> {
        const choice = await vscode.window.showWarningMessage(unavailableWarning(reason), "Open Settings", "Show Log", "Turn Off");
        if (choice === "Open Settings") {
            await vscode.commands.executeCommand("workbench.action.openSettings", "hexana.languageServer");
        } else if (choice === "Show Log") {
            this.showLog();
        } else if (choice === "Turn Off") {
            await turnOff();
        }
    }

    private now(): number {
        return this.deps.now?.() ?? Date.now();
    }

    /** An unexpected close of the server connection. */
    private onServerClosed(): "restart" | "doNotRestart" {
        if (this.disposed) return "doNotRestart";
        const decision = recordClose(this.closes, this.now());
        this.closes = decision.history;
        if (decision.restart) {
            this.log("The language server stopped unexpectedly; restarting it.");
            this.state = "restarting";
            this.awaitingAutoRestart = true;
            this.stopListeners.fire({ final: false });
            return "restart";
        }
        this.log("The language server stopped after repeated crashes; it is not restarted.");
        this.state = "terminal";
        this.awaitingAutoRestart = false;
        this.stopListeners.fire({ final: true });
        if (!this.crashLoopWarned) {
            this.crashLoopWarned = true;
            void this.showCrashLoopWarning();
        }
        return "doNotRestart";
    }

    private async showCrashLoopWarning(): Promise<void> {
        const choice = await vscode.window.showWarningMessage(CRASH_LOOP_WARNING, "Show Log", "Restart");
        if (choice === "Show Log") {
            this.showLog();
        } else if (choice === "Restart") {
            await vscode.commands.executeCommand(RESTART_COMMAND);
        }
    }

    private onClientState(change: { oldState: ClientState; newState: ClientState }): void {
        if (!this.awaitingAutoRestart) return;
        if (change.newState === "running") {
            this.awaitingAutoRestart = false;
            this.state = "running";
            this.restartListeners.fire();
        } else if (change.oldState === "starting" && change.newState === "stopped") {
            // The automatic restart itself failed; that counts as another close.
            this.awaitingAutoRestart = false;
            if (this.onServerClosed() === "restart") {
                void this.client?.start().catch((error) => this.log(`Restarting the server failed: ${String(error)}`));
            }
        }
    }
}

/** Sets `hexana.languageServer.enabled` to false in the most specific scope that turns it on. */
async function turnOff(): Promise<void> {
    const config = vscode.workspace.getConfiguration("hexana");
    const key = "languageServer.enabled";
    const scopes = config.inspect<boolean>(key);
    const target = scopes?.workspaceFolderValue !== undefined
        ? vscode.ConfigurationTarget.WorkspaceFolder
        : scopes?.workspaceValue !== undefined
            ? vscode.ConfigurationTarget.Workspace
            : vscode.ConfigurationTarget.Global;
    await config.update(key, false, target);
}

/** The per-window controller over [deps]. */
export function createLanguageServerController(deps: ControllerDeps): LanguageServerHost {
    return new LanguageServerController(deps);
}

/** Registers `hexana.languageServer.restart`, which calls `host.restart()`. */
export function registerRestartCommand(host: LanguageServerHost): Disposable {
    return vscode.commands.registerCommand(RESTART_COMMAND, () => host.restart());
}
