import * as childProcess from "child_process";
import * as vscode from "vscode";
import {
    CloseAction,
    ErrorAction,
    LanguageClient,
    RevealOutputChannelOn,
    State,
} from "vscode-languageclient/node";
import {
    CancellationLike,
    ClientFactoryOptions,
    ClientState,
    Disposable,
    HexanaLanguageClient,
    PROTOCOL_VERSION,
    ServerStartError,
} from "./languageServerClient";

/** How long a failed start waits for the process exit code, so the reason can name it. */
const EXIT_CODE_GRACE_MS = 1000;

function startError(kind: "exited" | "protocolMismatch", exitCode?: number): ServerStartError {
    return Object.assign(new Error(`The Hexana language server did not start: ${kind}`), { kind, exitCode });
}

function toClientState(state: State): ClientState {
    switch (state) {
        case State.Running:
            return "running";
        case State.Starting:
            return "starting";
        default:
            return "stopped";
    }
}

/** An output channel that forwards what vscode-languageclient writes (including server stderr) to [log]. */
function forwardingChannel(log: (line: string) => void): vscode.OutputChannel {
    let pending = "";
    const append = (text: string): void => {
        pending += text;
        const lines = pending.split(/\r?\n/);
        pending = lines.pop() ?? "";
        lines.forEach(log);
    };
    return {
        name: "Hexana Language Server",
        append,
        appendLine: (line: string) => append(`${line}\n`),
        replace: () => undefined,
        clear: () => undefined,
        show: () => undefined,
        hide: () => undefined,
        dispose: () => undefined,
    } as vscode.OutputChannel;
}

/**
 * [HexanaLanguageClient] over vscode-languageclient's `LanguageClient`. The process is spawned here, without a
 * shell, so the first log line can name its pid; vscode-languageclient owns the framing, the handshake and the
 * restart after an unexpected close, which [ClientFactoryOptions.onServerClosed] decides.
 */
export function createVscodeLanguageClient(options: ClientFactoryOptions): HexanaLanguageClient {
    let exit: { code: number | undefined } | undefined;
    let exitListeners: Array<() => void> = [];
    /** True while our own `start()` runs: a close then is a failed start, reported by `start()` itself. */
    let explicitStart = false;

    const serverOptions = async (): Promise<childProcess.ChildProcess> => {
        exit = undefined;
        const child = childProcess.spawn(options.launch.command, options.launch.args, { shell: false, stdio: "pipe" });
        options.log(
            `Starting hexana-language-server ${options.serverVersion ?? "unknown"} with ${options.launch.command} ` +
            `(Java ${options.javaVersion ?? "unknown"}, pid ${child.pid ?? "unknown"})`,
        );
        child.on("exit", (code, signal) => {
            exit = { code: code ?? undefined };
            options.log(`The language server process exited (${signal ? `signal ${signal}` : `exit code ${code}`}).`);
            const listeners = exitListeners;
            exitListeners = [];
            listeners.forEach((listener) => listener());
        });
        child.on("error", (error) => options.log(`The language server process failed: ${error.message}`));
        return child;
    };

    const client = new LanguageClient(
        "hexana",
        "Hexana Language Server",
        serverOptions,
        {
            documentSelector: [],
            outputChannel: forwardingChannel(options.log),
            revealOutputChannelOn: RevealOutputChannelOn.Never,
            initializationOptions: { protocolVersion: PROTOCOL_VERSION, clientVersion: options.serverVersion },
            initializationFailedHandler: () => false,
            errorHandler: {
                error: () => ({ action: ErrorAction.Continue, handled: true }),
                closed: () => {
                    // A close during any start is reported by start() (ours) or by the state change (a restart's).
                    if (explicitStart || client.state === State.Starting) {
                        return { action: CloseAction.DoNotRestart, handled: true };
                    }
                    return options.onServerClosed() === "restart"
                        ? { action: CloseAction.Restart, handled: true }
                        : { action: CloseAction.DoNotRestart, handled: true };
                },
            },
        },
    );

    const waitForExit = (): Promise<void> => new Promise((resolve) => {
        if (exit) {
            resolve();
            return;
        }
        const timer = setTimeout(resolve, EXIT_CODE_GRACE_MS);
        exitListeners.push(() => {
            clearTimeout(timer);
            resolve();
        });
    });

    return {
        get state(): ClientState {
            return toClientState(client.state);
        },

        async start(): Promise<void> {
            explicitStart = true;
            try {
                await client.start();
            } catch (error) {
                if ((error as { code?: number }).code === -32602) throw startError("protocolMismatch");
                await waitForExit();
                throw startError("exited", exit?.code);
            } finally {
                explicitStart = false;
            }
            const experimental = client.initializeResult?.capabilities?.experimental as
                { hexana?: { protocolVersion?: number } } | undefined;
            if (experimental?.hexana?.protocolVersion !== PROTOCOL_VERSION) {
                await client.stop().catch(() => undefined);
                throw startError("protocolMismatch");
            }
        },

        async stop(): Promise<void> {
            if (client.state === State.Stopped) return;
            await client.stop(5000);
        },

        sendRequest<R>(method: string, params?: unknown, token?: CancellationLike): Promise<R> {
            // vscode-jsonrpc sends a trailing `undefined` as a second positional parameter, which the server rejects.
            return token
                ? client.sendRequest<R>(method, params, token as vscode.CancellationToken)
                : client.sendRequest<R>(method, params);
        },

        sendNotification(method: string, params?: unknown): Promise<void> {
            return client.sendNotification(method, params);
        },

        onNotification(method: string, handler: (params: any) => void): Disposable {
            return client.onNotification(method, handler);
        },

        onDidChangeState(listener: (change: { oldState: ClientState; newState: ClientState }) => void): Disposable {
            return client.onDidChangeState((event) => listener({
                oldState: toClientState(event.oldState),
                newState: toClientState(event.newState),
            }));
        },
    };
}
