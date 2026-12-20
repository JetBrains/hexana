import Module = require('module');

type CommandHandler = (...args: unknown[]) => unknown;

export interface ProgressReport {
    increment?: number;
    message?: string;
}

/** What `WorkspaceConfiguration.inspect` returns: the value per scope, unset scopes absent. */
export interface MockInspectResult {
    defaultValue?: unknown;
    globalValue?: unknown;
    workspaceValue?: unknown;
    workspaceFolderValue?: unknown;
}

export interface MockConfiguration {
    values: Record<string, unknown>;
    get<T>(key: string, defaultValue: T): T;
    inspect(key: string): MockInspectResult | undefined;
    update(key: string, value: unknown, target?: unknown): Promise<void>;
}

/** A `showWarningMessage` call: the text and the button labels offered. */
export interface MockWarning {
    message: string;
    buttons: string[];
}

/** A `WorkspaceConfiguration.update` call, with the key expanded to the full setting id. */
export interface MockConfigUpdate {
    key: string;
    value: unknown;
    target: unknown;
}

export interface MockOutputChannel {
    name: string;
    lines: string[];
    /** How many times `show()` was called. */
    shown: number;
    disposed: boolean;
}

/** The parts of `vscode.env` a test may change between cases. */
export interface MockEnv {
    remoteName?: string;
    isTelemetryEnabled: boolean;
}

export class MockMcpStdioServerDefinition {
    public cwd?: unknown;

    constructor(
        public readonly label: string,
        public command: string,
        public args: string[] = [],
        public env: Record<string, string | number | null> = {},
        public version?: string,
    ) {}
}

/** A terminal the extension opened, with the text it sent there. */
export interface MockTerminal {
    name?: string;
    sent: string[];
}

export interface VscodeMock {
    commands: Map<string, CommandHandler>;
    messages: string[];
    messageActions: Array<string | undefined>;
    errors: string[];
    terminals: MockTerminal[];
    debugConfigurations: Array<Record<string, unknown>>;
    openedExternal: string[];
    providers: Map<string, unknown>;
    progressReports: ProgressReport[];
    settings: Record<string, unknown>;
    /** `showWarningMessage` calls, in order. */
    warnings: MockWarning[];
    /** Button label each `showWarningMessage` call resolves with, consumed in order; `undefined` dismisses. */
    warningActions: Array<string | undefined>;
    /** Every `commands.executeCommand` call, whether or not a handler is registered. */
    executedCommands: Array<{ name: string; args: unknown[] }>;
    /** `WorkspaceConfiguration.update` calls, in order. They also change [settings]. */
    configUpdates: MockConfigUpdate[];
    /**
     * Where each setting is set, for `WorkspaceConfiguration.inspect`, keyed by the full setting id.
     * A setting present in [settings] but absent here is reported as a user-level (global) value.
     */
    settingScopes: Record<string, MockInspectResult>;
    outputChannels: Map<string, MockOutputChannel>;
    env: MockEnv;
    module: unknown;
    restore(): void;
}

export function installVscodeMock(): VscodeMock {
    const commands = new Map<string, CommandHandler>();
    const messages: string[] = [];
    const messageActions: Array<string | undefined> = [];
    const errors: string[] = [];
    const terminals: MockTerminal[] = [];
    const debugConfigurations: Array<Record<string, unknown>> = [];
    const openedExternal: string[] = [];
    const providers = new Map<string, unknown>();
    const progressReports: ProgressReport[] = [];
    const settings: Record<string, unknown> = {};
    const warnings: MockWarning[] = [];
    const warningActions: Array<string | undefined> = [];
    const executedCommands: Array<{ name: string; args: unknown[] }> = [];
    const configUpdates: MockConfigUpdate[] = [];
    const settingScopes: Record<string, MockInspectResult> = {};
    const outputChannels = new Map<string, MockOutputChannel>();
    const env: MockEnv = { isTelemetryEnabled: true };

    class Disposable {
        constructor(private readonly callOnDispose?: () => void) {}

        public static from(...disposables: Array<{ dispose(): unknown }>): Disposable {
            return new Disposable(() => disposables.forEach((disposable) => disposable.dispose()));
        }

        public dispose(): void {
            this.callOnDispose?.();
        }
    }

    class CancellationTokenSource {
        private listeners: Array<() => unknown> = [];

        public readonly token: {
            isCancellationRequested: boolean;
            onCancellationRequested(listener: () => unknown): { dispose(): void };
        } = {
            isCancellationRequested: false,
            onCancellationRequested: (listener: () => unknown): { dispose(): void } => {
                this.listeners.push(listener);
                return { dispose: () => { this.listeners = this.listeners.filter((candidate) => candidate !== listener); } };
            },
        };

        public cancel(): void {
            if (this.token.isCancellationRequested) {
                return;
            }
            this.token.isCancellationRequested = true;
            for (const listener of [...this.listeners]) {
                listener();
            }
        }

        public dispose(): void {
            this.listeners = [];
        }
    }

    class EventEmitter<T> {
        private listeners: Array<(event: T) => unknown> = [];

        public event = (listener: (event: T) => unknown): { dispose(): void } => {
            this.listeners.push(listener);
            return {
                dispose: () => {
                    this.listeners = this.listeners.filter((candidate) => candidate !== listener);
                },
            };
        };

        public fire(event: T): void {
            for (const listener of this.listeners) {
                listener(event);
            }
        }

        public dispose(): void {
            this.listeners = [];
        }
    }

    const vscodeModule = {
        commands: {
            registerCommand: (name: string, handler: CommandHandler) => {
                commands.set(name, handler);
                return { dispose: () => commands.delete(name) };
            },
            executeCommand: async (name: string, ...args: unknown[]) => {
                executedCommands.push({ name, args });
                const handler = commands.get(name);
                return handler?.(...args);
            },
        },
        debug: {
            startDebugging: async (_folder: unknown, configuration: Record<string, unknown>) => {
                debugConfigurations.push(configuration);
                return true;
            },
        },
        env: Object.assign(env, {
            onDidChangeTelemetryEnabled: () => ({ dispose: () => undefined }),
            openExternal: (uri: { toString(): string }) => {
                openedExternal.push(uri.toString());
                return Promise.resolve(true);
            },
        }),
        CancellationTokenSource,
        ConfigurationTarget: { Global: 1, Workspace: 2, WorkspaceFolder: 3 },
        Disposable,
        EventEmitter,
        lm: {
            registerMcpServerDefinitionProvider: (id: string, provider: unknown) => {
                providers.set(id, provider);
                return { dispose: () => providers.delete(id) };
            },
        },
        McpStdioServerDefinition: MockMcpStdioServerDefinition,
        ProgressLocation: {
            Notification: 15,
        },
        Uri: {
            file: (fsPath: string) => ({
                fsPath,
                path: fsPath,
                toString: () => fsPath,
            }),
            joinPath: (base: { fsPath: string; path: string }, ...segments: string[]) => {
                const joined = [base.fsPath, ...segments]
                    .map((segment, index) => index === 0 ? segment.replace(/[\\/]$/, '') : segment.replace(/^[\\/]/, ''))
                    .join('/');
                return {
                    fsPath: joined,
                    path: joined,
                    toString: () => joined,
                };
            },
            parse: (value: string) => ({
                fsPath: value,
                path: value,
                toString: () => value,
            }),
        },
        window: {
            showInformationMessage: async (message: string) => {
                messages.push(message);
                return messageActions.shift();
            },
            showWarningMessage: async (message: string, ...items: unknown[]) => {
                warnings.push({ message, buttons: items.filter((item): item is string => typeof item === 'string') });
                return warningActions.shift();
            },
            showErrorMessage: async (message: string) => {
                errors.push(message);
                return undefined;
            },
            createTerminal: (options: { name?: string }) => {
                const terminal: MockTerminal = { name: options.name, sent: [] };
                terminals.push(terminal);
                return { show: () => undefined, sendText: (text: string) => { terminal.sent.push(text); } };
            },
            createOutputChannel: (name: string): unknown => {
                const channel: MockOutputChannel = { name, lines: [], shown: 0, disposed: false };
                outputChannels.set(name, channel);
                return {
                    name,
                    appendLine: (line: string) => { channel.lines.push(line); },
                    append: (text: string) => { channel.lines.push(text); },
                    show: () => { channel.shown++; },
                    hide: () => undefined,
                    clear: () => { channel.lines.length = 0; },
                    dispose: () => { channel.disposed = true; },
                };
            },
            withProgress: async (_options: unknown, task: (progress: { report(value: ProgressReport): void }) => Promise<unknown>) => {
                return task({
                    report: (value: ProgressReport) => {
                        progressReports.push(value);
                    },
                });
            },
        },
        workspace: {
            getConfiguration: (section: string): MockConfiguration => ({
                values: settings,
                get: <T>(key: string, defaultValue: T): T => {
                    const fullKey = section ? `${section}.${key}` : key;
                    if (Object.prototype.hasOwnProperty.call(settings, fullKey)) {
                        return settings[fullKey] as T;
                    }
                    if (Object.prototype.hasOwnProperty.call(settings, key)) {
                        return settings[key] as T;
                    }
                    return defaultValue;
                },
                inspect: (key: string): MockInspectResult | undefined => {
                    const fullKey = section ? `${section}.${key}` : key;
                    if (Object.prototype.hasOwnProperty.call(settingScopes, fullKey)) {
                        return settingScopes[fullKey];
                    }
                    return Object.prototype.hasOwnProperty.call(settings, fullKey)
                        ? { globalValue: settings[fullKey] }
                        : {};
                },
                update: async (key: string, value: unknown, target?: unknown): Promise<void> => {
                    const fullKey = section ? `${section}.${key}` : key;
                    configUpdates.push({ key: fullKey, value, target });
                    settings[fullKey] = value;
                },
            }),
            onDidChangeConfiguration: () => ({ dispose: () => undefined }),
        },
    };

    const moduleWithLoader = Module as unknown as { _load: (...args: unknown[]) => unknown };
    const originalLoad = moduleWithLoader._load;
    moduleWithLoader._load = function patchedLoad(
        request: string,
        parent: NodeModule | null,
        isMain: boolean,
    ): unknown {
        if (request === 'vscode') {
            return vscodeModule;
        }
        return originalLoad(request, parent, isMain);
    } as (...args: unknown[]) => unknown;

    return {
        commands,
        messages,
        messageActions,
        errors,
        terminals,
        debugConfigurations,
        openedExternal,
        providers,
        progressReports,
        settings,
        warnings,
        warningActions,
        executedCommands,
        configUpdates,
        settingScopes,
        outputChannels,
        env,
        module: vscodeModule,
        restore: () => {
            moduleWithLoader._load = originalLoad;
        },
    };
}
