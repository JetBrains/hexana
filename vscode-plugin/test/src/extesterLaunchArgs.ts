/**
 * Installed into the ExTester CLI process through the `extesterPreload.ts` `node --require` hook (see `run-tests.ts`).
 *
 * Since vscode-extension-tester 8.25.0, VS Code is always launched with `--disable-telemetry`. That forces
 * `vscode.env.isTelemetryEnabled` to `false` regardless of `telemetry.telemetryLevel` in the test settings, so the
 * Hexana extension (correctly) refuses to send analytics and the fake-PostHog assertions can never pass.
 * ExTester has no option to drop that flag, so filter it out of the ChromeDriver launch arguments here.
 */
import * as path from 'path';

export const STRIPPED_VSCODE_LAUNCH_ARGS: readonly string[] = ['--disable-telemetry'];

export function stripLaunchArgs(args: unknown[]): unknown[] {
    return args.flat().filter(arg => !(typeof arg === 'string' && STRIPPED_VSCODE_LAUNCH_ARGS.includes(arg)));
}

export function installLaunchArgFilter(): void {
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
        return original.apply(this, stripLaunchArgs(args));
    };
}
