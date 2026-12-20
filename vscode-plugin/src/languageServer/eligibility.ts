/** The parts of a `vscode.Uri` eligibility looks at. */
export interface UriLike {
    scheme: string;
    fsPath: string;
    path?: string;
    query?: string;
    toString(): string;
}

/** gzip payloads are inflated by the host on the current path, so the server does not serve them yet. */
const GZIP_NAME = /\.(gz|tgz)$/i;

/**
 * Whether a document opens through the language server: only with the setting on, and only for a local file
 * that is not gzip. Nested modules, archive entries, diffs and in-memory documents use the `hexana-module`
 * scheme and keep the current path, as does every other scheme.
 */
export function isLanguageServerEligible(input: { enabled: boolean; uri: UriLike }): boolean {
    const { enabled, uri } = input;
    return enabled && uri.scheme === "file" && !GZIP_NAME.test(uri.fsPath);
}
