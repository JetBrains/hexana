/**
 * Installed into the ExTester CLI process through the `extesterPreload.ts` `node --require` hook (see `run-tests.ts`).
 *
 * Since vscode-extension-tester 8.25.0, VS Code is always launched with `--disable-telemetry`. That forces
 * `vscode.env.isTelemetryEnabled` to `false` regardless of `telemetry.telemetryLevel` in the test settings, so the
 * Hexana extension (correctly) refuses to send analytics and the fake-PostHog assertions can never pass.
 *
 * Simply dropping the flag would also let VS Code itself send product telemetry to Microsoft from CI and developer
 * machines (`telemetry.telemetryLevel` is `all` in the test settings, which `isTelemetryEnabled` requires). Instead the
 * flag is replaced with VS Code's extension-test "logging only" mode: when `--extensionTestsPath` is set, VS Code keeps
 * the configured telemetry level (so `isTelemetryEnabled` stays `true` for Hexana, whose events go to the local fake
 * PostHog server) but never creates its Microsoft telemetry senders. The tests path is a runner that never settles, so
 * VS Code does not exit; ExTester's own `--hidden_window` mode relies on the same pair of arguments.
 */
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';

export const DISABLE_TELEMETRY_ARG = '--disable-telemetry';
const EXTENSION_TESTS_PATH_ARG = '--extensionTestsPath';
const EXTENSION_DEVELOPMENT_PATH_ARG = '--extensionDevelopmentPath';

/**
 * Replaces `--disable-telemetry` with the logging-only arguments pointing at [hostDir]. Arguments that ExTester already
 * set itself (its hidden window mode passes both paths) are kept and not duplicated.
 */
export function toLoggingOnlyLaunchArgs(args: unknown[], hostDir: string): unknown[] {
    const flat = args.flat();
    if (!flat.includes(DISABLE_TELEMETRY_ARG)) {
        return flat;
    }
    const hasArg = (name: string) => flat.some(arg => typeof arg === 'string' && arg.startsWith(`${name}=`));
    const result = flat.filter(arg => arg !== DISABLE_TELEMETRY_ARG);
    if (!hasArg(EXTENSION_TESTS_PATH_ARG)) {
        result.push(`${EXTENSION_TESTS_PATH_ARG}=${path.join(hostDir, 'keepalive.js')}`);
        if (!hasArg(EXTENSION_DEVELOPMENT_PATH_ARG)) {
            result.push(`${EXTENSION_DEVELOPMENT_PATH_ARG}=${hostDir}`);
        }
    }
    return result;
}

/** Writes the no-op development extension whose test runner keeps VS Code open in logging-only mode. */
export function writeLoggingOnlyHost(hostDir: string): void {
    fs.mkdirSync(hostDir, { recursive: true });
    fs.writeFileSync(path.join(hostDir, 'package.json'), JSON.stringify({
        name: 'hexana-ui-tests-logging-only-host',
        displayName: 'Hexana UI tests logging-only host',
        description: 'Keeps VS Code in extension-test logging-only telemetry mode while ExTester drives it.',
        publisher: 'hexana-tests',
        version: '0.0.1',
        engines: { vscode: '^1.102.0' },
    }, null, 2));
    fs.writeFileSync(
        path.join(hostDir, 'keepalive.js'),
        '// VS Code exits once an extension test runner settles; ExTester drives the UI from outside.\n' +
            'exports.run = () => new Promise(() => {});\n',
    );
}

export function installLoggingOnlyLaunch(): void {
    const hostDir = path.join(process.env.TEST_RESOURCES || os.tmpdir(), 'hexana-logging-only-host');
    writeLoggingOnlyHost(hostDir);

    // Resolve selenium-webdriver exactly as ExTester's browser.js does, so the patched class is the one it uses.
    const extesterDir = path.dirname(require.resolve('vscode-extension-tester/package.json'));
    const chromePath = require.resolve('selenium-webdriver/chrome', { paths: [extesterDir] });
    const chrome = require(chromePath) as {
        Options: { prototype: { addArguments(...args: unknown[]): unknown } };
    };
    const original = chrome.Options.prototype.addArguments;
    if (typeof original !== 'function') {
        throw new Error(`selenium-webdriver Options.addArguments not found in ${chromePath}`);
    }
    chrome.Options.prototype.addArguments = function (this: unknown, ...args: unknown[]): unknown {
        return original.apply(this, toLoggingOnlyLaunchArgs(args, hostDir));
    };
}
