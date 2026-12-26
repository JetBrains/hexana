import Module = require('module');

type CommandHandler = (...args: unknown[]) => unknown;

export interface ProgressReport {
    increment?: number;
    message?: string;
}

export interface MockConfiguration {
    values: Record<string, unknown>;
    get<T>(key: string, defaultValue: T): T;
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
    warnings: string[];
    errors: string[];
    terminals: MockTerminal[];
    debugConfigurations: Array<Record<string, unknown>>;
    openedExternal: string[];
    providers: Map<string, unknown>;
    progressReports: ProgressReport[];
    settings: Record<string, unknown>;
    module: unknown;
    restore(): void;
}

export function installVscodeMock(): VscodeMock {
    const commands = new Map<string, CommandHandler>();
    const messages: string[] = [];
    const messageActions: Array<string | undefined> = [];
    const warnings: string[] = [];
    const errors: string[] = [];
    const terminals: MockTerminal[] = [];
    const debugConfigurations: Array<Record<string, unknown>> = [];
    const openedExternal: string[] = [];
    const providers = new Map<string, unknown>();
    const progressReports: ProgressReport[] = [];
    const settings: Record<string, unknown> = {};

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
        env: {
            isTelemetryEnabled: true,
            onDidChangeTelemetryEnabled: () => ({ dispose: () => undefined }),
            openExternal: (uri: { toString(): string }) => {
                openedExternal.push(uri.toString());
                return Promise.resolve(true);
            },
        },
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
            showWarningMessage: async (message: string) => {
                warnings.push(message);
                return undefined;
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
        warnings,
        errors,
        terminals,
        debugConfigurations,
        openedExternal,
        providers,
        progressReports,
        settings,
        module: vscodeModule,
        restore: () => {
            moduleWithLoader._load = originalLoad;
        },
    };
}
