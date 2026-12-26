import * as fs from "fs";
import * as os from "os";
import * as path from "path";
import * as vscode from "vscode";
import { readPrefix } from "../largeFiles";
import { createEditorRouter, EditorRouter, PanelLike } from "./editorRouter";
import { remotePlace } from "./fallbackReason";
import { discoverJava, nodeJavaProbe } from "./javaRuntime";
import { createLanguageServerController, LanguageServerHost, registerRestartCommand } from "./languageServerClient";
import { FileChangeType, FileWatch } from "./remoteDocumentSession";

/** Whether `hexana.languageServer.enabled` is on for this window. */
export function languageServerEnabled(): boolean {
    return vscode.workspace.getConfiguration("hexana").get<boolean>("languageServer.enabled", false);
}

/** Whether the bundled server jars are present in `<extension>/server/lib`. */
function serverFilesPresent(extensionPath: string): boolean {
    try {
        return fs.readdirSync(path.join(extensionPath, "server", "lib")).some((name) => name.endsWith(".jar"));
    } catch {
        return false;
    }
}

/** A watcher on one file, forwarding create, change and delete events. */
const watchFile: FileWatch = (uri, onChange) => {
    const fsPath = uri.fsPath;
    const watcher = vscode.workspace.createFileSystemWatcher(
        new vscode.RelativePattern(vscode.Uri.file(path.dirname(fsPath)), path.basename(fsPath)),
    );
    const forward = (type: FileChangeType) => (changed: vscode.Uri): void => {
        if (changed.fsPath === fsPath) onChange(type);
    };
    const subscriptions = [
        watcher.onDidCreate(forward(1)),
        watcher.onDidChange(forward(2)),
        watcher.onDidDelete(forward(3)),
        watcher,
    ];
    return { dispose: () => subscriptions.forEach((subscription) => subscription.dispose()) };
};

export interface LanguageServerWiring {
    host: LanguageServerHost;
    router: EditorRouter;
}

/**
 * The production language server pieces of one window: the controller (which spawns nothing until the first
 * eligible open with the setting on), the restart command, and the editor router.
 */
export function createLanguageServerWiring(
    context: vscode.ExtensionContext,
    loadBuiltin: (panel: PanelLike, fallback?: { reason: string }) => Promise<void>,
    captureOpened: (fileName: string, prefix: Uint8Array, fileSize: number) => void,
): LanguageServerWiring {
    const host = createLanguageServerController({
        extensionPath: context.extensionPath,
        extensionVersion: String(context.extension.packageJSON.version ?? "unknown"),
        discoverJava: () => discoverJava(
            vscode.workspace.getConfiguration("hexana").get<string>("languageServer.javaHome", ""),
            nodeJavaProbe(),
        ),
        serverFilesPresent: () => serverFilesPresent(context.extensionPath),
        // Loaded on first use, so a window with the setting off never loads the LSP client library.
        // eslint-disable-next-line @typescript-eslint/no-var-requires
        createClient: (options) => require("./languageClientAdapter").createVscodeLanguageClient(options),
        place: () => remotePlace(vscode.env.remoteName, os.hostname()),
    });
    context.subscriptions.push(registerRestartCommand(host) as vscode.Disposable);
    const router = createEditorRouter({
        isEnabled: languageServerEnabled,
        createHost: () => host,
        loadBuiltin: (panel, _uri, fallback) => loadBuiltin(panel, fallback),
        analytics: {
            readPrefix: (uri, length) => readPrefix(uri as vscode.Uri, length),
            captureOpened,
        },
        watch: watchFile,
    });
    return { host, router };
}
