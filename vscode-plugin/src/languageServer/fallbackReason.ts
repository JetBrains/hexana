import { JavaDiscovery } from "./javaRuntime";

/** Why the language server is not used: a Java discovery result or a start-up failure. */
export type FallbackCause =
    | JavaDiscovery
    | { kind: "serverFilesMissing" }
    | { kind: "exitedDuringStart"; exitCode?: number }
    | { kind: "initializeTimeout" }
    | { kind: "protocolMismatch" }
    | { kind: "crashLoop" };

/**
 * The bare reason shown in the fallback warning and the badge tooltip, without a trailing period.
 * [place] (`''` locally) names the remote host in the Java reasons, because Java must exist where the
 * extension host runs.
 */
export function fallbackReason(cause: FallbackCause, place: string): string {
    switch (cause.kind) {
        case "notFound":
            return `no Java runtime found${place} (set hexana.languageServer.javaHome or JAVA_HOME)`;
        case "tooOld":
            return `Java ${cause.version} found at ${cause.path}${place}, Java 22 or later is required`;
        case "invalidJavaHome":
            return `hexana.languageServer.javaHome does not contain bin/java${place}`;
        case "serverFilesMissing":
            return "the server files are missing from this installation; reinstall the extension";
        case "exitedDuringStart":
            return `the server exited during start-up (exit code ${cause.exitCode ?? "unknown"})`;
        case "initializeTimeout":
            return "the server did not respond within 20 seconds";
        case "protocolMismatch":
            return "the server version does not match the extension; reinstall the extension";
        case "crashLoop":
            return "the server stopped after repeated crashes";
        case "ok":
            return "";
    }
}

/** `''` locally, `' on <hostname> (<remoteName>)'` in a remote window. */
export function remotePlace(remoteName: string | undefined, hostname: string): string {
    return remoteName ? ` on ${hostname} (${remoteName})` : "";
}

/** The once-per-window warning when the server cannot start. */
export function unavailableWarning(reason: string): string {
    return `Hexana language server is unavailable: ${reason}. Files open in the built-in viewer.`;
}

/** The `Built-in viewer` badge tooltip when the server was unavailable. */
export function fallbackTooltip(reason: string): string {
    return `The Hexana language server is unavailable: ${reason}.`;
}

/** The `Built-in viewer` badge tooltip when the user chose the built-in viewer. */
export const ON_REQUEST_TOOLTIP = "Opened in the built-in viewer on request. Reopen the file to use the language server.";

/** The once-per-window warning after the server crashed repeatedly. */
export const CRASH_LOOP_WARNING =
    "The Hexana language server stopped after repeated crashes. New files open in the built-in viewer.";
