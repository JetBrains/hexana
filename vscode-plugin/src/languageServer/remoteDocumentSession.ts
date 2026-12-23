import { pathToFileURL } from "url";
import * as vscode from "vscode";
import { toWebviewBytes } from "../scriptBinaryRead";
import { UriLike } from "./eligibility";
import { CancellationLike, Disposable, LanguageServerHost } from "./languageServerClient";

/** The `remote-request` methods the host relays; every other method is refused. */
export const REMOTE_REQUEST_METHODS: readonly string[] = ["hexana/structure", "hexana/tabs", "hexana/tab", "hexana/tableRows"];

/** The prefix read for the `binary_opened` analytics event, the same 64 KiB the format detection needs. */
export const ANALYTICS_PREFIX_BYTES = 64 * 1024;

export type Posted = Record<string, any>;

export interface WebviewLike {
    postMessage(message: Posted): PromiseLike<boolean> | boolean;
}

export type SessionOpenOutcome =
    | { kind: "serving" }
    | { kind: "unavailable"; reason: string }
    | { kind: "openFailed"; error: { kind: string; message: string } };

/** The `binary_opened` event of a server-mode open: a prefix the host reads, and the size the server reports. */
export interface SessionAnalytics {
    readPrefix(uri: UriLike, length: number): Promise<Uint8Array>;
    captureOpened(fileName: string, prefix: Uint8Array, fileSize: number): void;
}

/** LSP `FileChangeType`: 1 created, 2 changed, 3 deleted. */
export type FileChangeType = 1 | 2 | 3;

/** Watches one file and reports its changes; the production host uses a `FileSystemWatcher`. */
export type FileWatch = (uri: UriLike, onChange: (type: FileChangeType) => void) => Disposable;

export interface SessionOptions {
    host: LanguageServerHost;
    webview: WebviewLike;
    uri: UriLike;
    fileName: string;
    analytics?: SessionAnalytics;
    watch?: FileWatch;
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
    /** Cancels in-flight requests (not an open: it is closed when it answers), sends `hexana/close`, stops posting. */
    dispose(): Promise<void>;
}

/** The `{kind, message}` of a failed request: the server's application error, or `internal` for anything else. */
export function requestError(error: unknown): { kind: string; message: string } {
    const data = (error as { data?: { kind?: unknown; message?: unknown } } | undefined)?.data;
    if (data && typeof data.kind === "string") {
        return { kind: data.kind, message: typeof data.message === "string" ? data.message : String(error) };
    }
    const message = error instanceof Error ? error.message : String(error);
    return { kind: "internal", message: message || "internal error" };
}

/** The `<message>` of the open-failed state for a failed `hexana/open`. */
function openFailureMessage(error: { kind: string; message: string }): string {
    switch (error.kind) {
        case "ioError":
        case "tooLarge":
            return error.message;
        case "fileGone":
            return "the file no longer exists";
        default:
            return "internal error, see the log";
    }
}

/**
 * The local refusal for a request of the old view while no document is open: after a file change or a server stop,
 * until the next `load-remote` replaces the view. Nothing goes to the server without a docId.
 */
const FILE_CHANGED = { kind: "fileChanged", message: "The file changed or the server stopped; the view is reloading." };

function toBytes(pattern: unknown): Uint8Array {
    if (pattern instanceof Uint8Array) return pattern;
    if (Array.isArray(pattern)) return Uint8Array.from(pattern as number[]);
    return new Uint8Array(0);
}

class Session implements RemoteDocumentSession {
    private docId: string | undefined;
    private disposed = false;
    /** The editor is in server mode: it has been offered to the server, so it hears about stops and restarts. */
    private serverMode = false;
    private analyticsSent = false;
    private readonly inFlight = new Set<vscode.CancellationTokenSource>();
    private readonly subscriptions: Disposable[] = [];

    constructor(private readonly options: SessionOptions) {
        const { host } = options;
        this.subscriptions.push(
            host.onNotification("hexana/documentChanged", (params) => this.onDocumentChanged(params)),
            host.onDidStop((event) => this.onServerStopped(event.final)),
            host.onDidRestart(() => this.onServerRestarted()),
        );
        if (options.watch) {
            this.subscriptions.push(options.watch(options.uri, (type) => this.onFileEvent(type)));
        }
    }

    public async open(): Promise<SessionOpenOutcome> {
        const { host } = this.options;
        // Nothing is starting after a crash loop: the server stays down until the restart command.
        if (!host.isRunning && host.state !== "terminal") {
            this.post({ type: "remote-status", phase: "starting", fileName: this.options.fileName });
        }
        const started = await host.ensureServer();
        if (!started.ok) return { kind: "unavailable", reason: started.reason };
        this.serverMode = true;
        return this.openDocument(true);
    }

    public async handleMessage(message: Posted): Promise<boolean> {
        switch (message.type) {
            case "read-byte-range":
                if (!this.disposed) void this.readRange(message);
                return true;
            case "search-bytes":
                if (!this.disposed) void this.search(message);
                return true;
            case "remote-request":
                if (!this.disposed) void this.relay(message);
                return true;
            case "remote-retry-open":
                if (!this.disposed) void this.open();
                return true;
            case "remote-show-log":
                this.options.host.showLog();
                return true;
            case "remote-restart-server":
                void this.options.host.restart();
                return true;
            default:
                return false;
        }
    }

    public async dispose(): Promise<void> {
        if (this.disposed) return;
        this.disposed = true;
        this.subscriptions.forEach((subscription) => subscription.dispose());
        for (const source of this.inFlight) source.cancel();
        this.inFlight.clear();
        await this.closeDocument();
    }

    private post(message: Posted): void {
        if (!this.disposed) void this.options.webview.postMessage(message);
    }

    private async openDocument(postStatus: boolean): Promise<SessionOpenOutcome> {
        const { host, uri, fileName } = this.options;
        if (postStatus) this.post({ type: "remote-status", phase: "opening", fileName });
        let open: { docId: string; fileName: string; fileSize: number; format: { label: string } };
        try {
            // No cancellation token: the server can register the document and still answer "cancelled", and nothing
            // could close it then. A session disposed meanwhile closes it below.
            open = await host.request<typeof open>("hexana/open", { path: uri.fsPath });
        } catch (error) {
            const failure = requestError(error);
            host.log(`hexana/open failed: ${failure.kind}: ${failure.message}`);
            const shown = { kind: failure.kind, message: openFailureMessage(failure) };
            this.post({ type: "remote-open-failed", ...shown });
            return { kind: "openFailed", error: shown };
        }
        if (this.disposed) {
            await this.close(open.docId);
            return { kind: "serving" };
        }
        this.docId = open.docId;
        this.post({ type: "load-remote", fileName, filePath: uri.fsPath, open });
        await this.captureOpened(open.fileSize);
        return { kind: "serving" };
    }

    private async captureOpened(fileSize: number): Promise<void> {
        const analytics = this.options.analytics;
        if (!analytics || this.analyticsSent) return;
        this.analyticsSent = true;
        try {
            const prefix = await analytics.readPrefix(this.options.uri, ANALYTICS_PREFIX_BYTES);
            analytics.captureOpened(this.options.fileName, prefix, fileSize);
        } catch (error) {
            this.options.host.log(`Reading the analytics prefix failed: ${String(error)}`);
        }
    }

    private async closeDocument(): Promise<void> {
        const docId = this.docId;
        this.docId = undefined;
        if (docId) await this.close(docId);
    }

    /** `hexana/close`. A failure is logged, also after dispose, and never fails the caller. */
    private async close(docId: string): Promise<void> {
        try {
            await this.options.host.request("hexana/close", { docId });
        } catch (error) {
            const failure = requestError(error);
            this.options.host.log(`hexana/close failed: ${failure.kind}: ${failure.message}`);
        }
    }

    /** A request that the session cancels when it is disposed. */
    private async request<R>(method: string, params: unknown): Promise<R> {
        const source = new vscode.CancellationTokenSource();
        this.inFlight.add(source);
        try {
            return await this.options.host.request<R>(method, params, source.token as CancellationLike);
        } finally {
            this.inFlight.delete(source);
            source.dispose();
        }
    }

    private async readRange(message: Posted): Promise<void> {
        const { requestId, offset, length } = message;
        if (!this.docId) {
            this.post({ type: "byte-range-content", requestId, error: FILE_CHANGED.message });
            return;
        }
        try {
            const result = await this.request<{ offset: number; data: string }>(
                "hexana/readRange",
                { docId: this.docId, offset, length },
            );
            this.post({ type: "byte-range-content", requestId, data: toWebviewBytes(Buffer.from(result.data, "base64")) });
        } catch (error) {
            const failure = this.logFailure("hexana/readRange", error);
            this.post({ type: "byte-range-content", requestId, error: failure.message });
        }
    }

    private async search(message: Posted): Promise<void> {
        const { requestId, from, reverse } = message;
        if (!this.docId) {
            this.post({ type: "search-bytes-result", requestId, error: FILE_CHANGED.message });
            return;
        }
        try {
            const pattern = Buffer.from(toBytes(message.pattern)).toString("base64");
            const result = await this.request<{ offset: number }>(
                "hexana/search",
                { docId: this.docId, pattern, from, reverse: reverse === true },
            );
            this.post({ type: "search-bytes-result", requestId, offset: result.offset });
        } catch (error) {
            const failure = this.logFailure("hexana/search", error);
            this.post({ type: "search-bytes-result", requestId, error: failure.message });
        }
    }

    private async relay(message: Posted): Promise<void> {
        const { requestId, method } = message;
        if (typeof method !== "string" || !REMOTE_REQUEST_METHODS.includes(method)) {
            this.post({
                type: "remote-response",
                requestId,
                error: { kind: "methodNotAllowed", message: `The method '${String(method)}' is not relayed to the language server.` },
            });
            return;
        }
        if (!this.docId) {
            this.post({ type: "remote-response", requestId, error: { ...FILE_CHANGED } });
            return;
        }
        const params = typeof message.params === "object" && message.params !== null ? message.params : {};
        try {
            const result = await this.request(method, { ...params, docId: this.docId });
            this.post({ type: "remote-response", requestId, result });
        } catch (error) {
            this.post({ type: "remote-response", requestId, error: this.logFailure(method, error) });
        }
    }

    private logFailure(method: string, error: unknown): { kind: string; message: string } {
        const failure = requestError(error);
        if (!this.disposed) this.options.host.log(`${method} failed: ${failure.kind}: ${failure.message}`);
        return failure;
    }

    private onDocumentChanged(params: { docId?: string; reason?: string }): void {
        if (this.disposed || !params || params.docId === undefined || params.docId !== this.docId) return;
        const reason = params.reason ?? "modified";
        this.post({ type: "remote-document-changed", reason });
        void (async () => {
            await this.closeDocument();
            if (reason !== "deleted" && !this.disposed) await this.openDocument(false);
        })();
    }

    private onFileEvent(type: FileChangeType): void {
        if (this.disposed || !this.docId) return;
        void this.options.host.notify("workspace/didChangeWatchedFiles", {
            changes: [{ uri: fileUriString(this.options.uri), type }],
        });
    }

    private onServerStopped(final: boolean): void {
        if (this.disposed || !this.serverMode) return;
        // The server forgets every document when it stops.
        this.docId = undefined;
        this.post({ type: "remote-server-stopped", final });
    }

    private onServerRestarted(): void {
        if (this.disposed || !this.serverMode) return;
        void this.openDocument(false);
    }
}

/** The `file:` URI of [uri] as Node builds it from the local path, close to what `Path.toUri()` gives on the JVM. */
function fileUriString(uri: UriLike): string {
    return pathToFileURL(uri.fsPath).href;
}

/** A relay between one webview and the language server for [options.uri]. */
export function createRemoteDocumentSession(options: SessionOptions): RemoteDocumentSession {
    return new Session(options);
}
