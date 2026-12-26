import * as childProcess from "child_process";
import * as fs from "fs";
import * as path from "path";

/** 22: the first Java with a final FFM API, which the server's file mapping needs. */
export const MIN_JAVA_VERSION = 22;

/** What [discoverJava] found. */
export type JavaDiscovery =
    | { kind: "ok"; path: string; version: number }
    | { kind: "notFound" }
    | { kind: "tooOld"; path: string; version: number }
    | { kind: "invalidJavaHome"; path: string };

/** The seams [discoverJava] uses, so it can be tested without a real Java or file system. */
export interface JavaProbe {
    env: Record<string, string | undefined>;
    platform: string;
    /** Whether [file] exists and is a regular file. */
    isFile(file: string): boolean;
    /** Runs [file] with [args] without a shell. Resolves with the output even for a non-zero exit. */
    exec(file: string, args: string[]): Promise<{ stdout: string; stderr: string; exitCode: number }>;
}

const PROBE_ARGS = ["-XshowSettings:properties", "-version"];

/**
 * The major Java version from `java -XshowSettings:properties -version` output, read from
 * `java.specification.version`. The 1.x scheme maps to its minor number (1.8 is 8).
 */
export function parseJavaSpecificationVersion(output: string): number | undefined {
    const match = /^\s*java\.specification\.version\s*=\s*(\S+)\s*$/m.exec(output);
    if (!match) return undefined;
    const parts = match[1].split(".");
    const first = Number(parts[0]);
    if (!Number.isInteger(first)) return undefined;
    if (first === 1 && parts.length > 1) {
        const minor = Number(parts[1]);
        return Number.isInteger(minor) ? minor : undefined;
    }
    return first;
}

function javaExecutable(home: string, platform: string): string {
    return path.join(home, "bin", platform === "win32" ? "java.exe" : "java");
}

async function check(executable: string, probe: JavaProbe): Promise<JavaDiscovery> {
    const { stdout, stderr } = await probe.exec(executable, PROBE_ARGS);
    const version = parseJavaSpecificationVersion(`${stderr}\n${stdout}`);
    if (version === undefined || version < MIN_JAVA_VERSION) {
        return { kind: "tooOld", path: executable, version: version ?? 0 };
    }
    return { kind: "ok", path: executable, version };
}

/**
 * Finds the Java that runs the server: the `hexana.languageServer.javaHome` setting, then `JAVA_HOME`,
 * then `java` on `PATH`. A blank setting counts as unset; a set setting without `bin/java` is reported
 * rather than skipped, so the user learns the setting is wrong.
 */
export async function discoverJava(javaHomeSetting: string, probe: JavaProbe): Promise<JavaDiscovery> {
    const setting = javaHomeSetting.trim();
    if (setting) {
        const executable = javaExecutable(setting, probe.platform);
        if (!probe.isFile(executable)) return { kind: "invalidJavaHome", path: setting };
        return check(executable, probe);
    }
    const javaHome = probe.env.JAVA_HOME?.trim();
    if (javaHome) {
        const executable = javaExecutable(javaHome, probe.platform);
        if (probe.isFile(executable)) return check(executable, probe);
    }
    const name = probe.platform === "win32" ? "java.exe" : "java";
    const pathVariable = probe.env.PATH ?? probe.env.Path ?? "";
    for (const dir of pathVariable.split(path.delimiter)) {
        if (!dir) continue;
        const executable = path.join(dir, name);
        if (probe.isFile(executable)) return check(executable, probe);
    }
    return { kind: "notFound" };
}

/** The probe over the real process environment and file system. */
export function nodeJavaProbe(): JavaProbe {
    return {
        env: process.env,
        platform: process.platform,
        isFile: (file) => {
            try {
                return fs.statSync(file).isFile();
            } catch {
                return false;
            }
        },
        exec: (file, args) => new Promise((resolve) => {
            childProcess.execFile(file, args, { timeout: 20_000 }, (error, stdout, stderr) => {
                const code = (error as { code?: unknown } | null)?.code;
                resolve({
                    stdout: String(stdout),
                    stderr: String(stderr),
                    exitCode: error ? (typeof code === "number" ? code : 1) : 0,
                });
            });
        }),
    };
}
