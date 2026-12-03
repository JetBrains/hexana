/**
 * Well-known macOS locations of LLDB tools, in lookup order.
 *
 * Homebrew no longer ships LLDB inside the `llvm` formula: `brew install lldb` installs it into
 * `<prefix>/opt/lldb/bin`. The standalone formula therefore wins, the pre-split `llvm` locations stay as a fallback
 * for older installations, and Apple's `/usr/bin` build (which lacks the Wasm process plugin) is the last resort.
 * Mirrors `WasmDebugRunner.resolveMacOsLldbPath` in the IntelliJ plugin.
 */
const MACOS_LLDB_DIRS: readonly string[] = [
    "/opt/homebrew/opt/lldb/bin",
    "/usr/local/opt/lldb/bin",
    "/opt/homebrew/opt/llvm/bin",
    "/usr/local/opt/llvm/bin",
    "/usr/bin",
];

/** Install hint shown when no LLDB tool is found. */
export const LLDB_INSTALL_HINT = "On macOS: `brew install lldb`; on Linux: `apt install lldb`.";

export function macOsLldbToolCandidates(tool: "lldb" | "lldb-dap"): string[] {
    return MACOS_LLDB_DIRS.map((dir) => `${dir}/${tool}`);
}

export function resolveMacOsLldbTool(
    tool: "lldb" | "lldb-dap",
    exists: (path: string) => boolean,
): string | null {
    return macOsLldbToolCandidates(tool).find(exists) ?? null;
}
