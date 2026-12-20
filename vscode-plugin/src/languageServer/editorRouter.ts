import { isLanguageServerEligible, UriLike } from "./eligibility";
import { fallbackTooltip, ON_REQUEST_TOOLTIP } from "./fallbackReason";
import { LanguageServerHost } from "./languageServerClient";
import {
    createRemoteDocumentSession,
    FileWatch,
    Posted,
    RemoteDocumentSession,
    SessionAnalytics,
    WebviewLike,
} from "./remoteDocumentSession";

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
    watch?: FileWatch;
}

export interface EditorRouter {
    /** The editor's webview is ready: serve it through the language server or through `loadBuiltin`. */
    openEditor(panel: PanelLike, uri: UriLike, fileName: string): Promise<{ mode: "server" | "builtin" }>;
    /** A webview message; true when the router consumed it (server-mode protocol, `remote-open-builtin`). */
    handleMessage(panel: PanelLike, message: Posted): Promise<boolean>;
    /** The panel was disposed. */
    closeEditor(panel: PanelLike): Promise<void>;
    dispose(): Promise<void>;
}

/** Decides, per editor, between the language server and the current open path, and relays server-mode messages. */
export function createEditorRouter(deps: RouterDeps): EditorRouter {
    let host: LanguageServerHost | undefined;
    const sessions = new Map<PanelLike, { session: RemoteDocumentSession; uri: UriLike }>();

    const hostOnce = (): LanguageServerHost => {
        if (!host) host = deps.createHost();
        return host;
    };

    return {
        async openEditor(panel, uri, fileName) {
            // A webview that reloads says `ready` again; its earlier session is replaced, not leaked.
            const previous = sessions.get(panel);
            if (previous) {
                sessions.delete(panel);
                await previous.session.dispose();
            }
            if (!isLanguageServerEligible({ enabled: deps.isEnabled(), uri })) {
                await deps.loadBuiltin(panel, uri);
                return { mode: "builtin" };
            }
            const session = createRemoteDocumentSession({
                host: hostOnce(),
                webview: panel.webview,
                uri,
                fileName,
                analytics: deps.analytics,
                watch: deps.watch,
            });
            sessions.set(panel, { session, uri });
            const outcome = await session.open();
            if (outcome.kind === "unavailable") {
                sessions.delete(panel);
                await session.dispose();
                await deps.loadBuiltin(panel, uri, { reason: fallbackTooltip(outcome.reason) });
                return { mode: "builtin" };
            }
            return { mode: "server" };
        },

        async handleMessage(panel, message) {
            const entry = sessions.get(panel);
            if (!entry) return false;
            if (message.type === "remote-open-builtin") {
                // Only on the user's request: the built-in viewer reads up to the configured head of the file.
                sessions.delete(panel);
                await entry.session.dispose();
                await deps.loadBuiltin(panel, entry.uri, { reason: ON_REQUEST_TOOLTIP });
                return true;
            }
            return entry.session.handleMessage(message);
        },

        async closeEditor(panel) {
            const entry = sessions.get(panel);
            if (!entry) return;
            sessions.delete(panel);
            await entry.session.dispose();
        },

        async dispose() {
            const all = [...sessions.values()];
            sessions.clear();
            await Promise.all(all.map((entry) => entry.session.dispose()));
            await host?.dispose();
        },
    };
}
