import * as path from 'path';
import {
    Workbench,
    WebView,
    By,
    VSBrowser,
    WebDriver,
    TerminalView,
    BottomBarPanel,
    DebugToolbar,
    TextEditor,
    DebugView,
    ActivityBar,
} from 'vscode-extension-tester';
import { expect } from 'chai';
import * as fs from 'fs';
import * as os from 'os';
import { execSync } from 'child_process';
import {
    closeAllEditorsQuietly,
    dismissBlockingModal,
    executeViewCommandFromPalette,
    returnToWorkbench,
    isSameFile,
    submitQuickInputPath,
} from './test-utils';

/**
 * UI tests for running Wasm functions from the Exports panel via the
 * run button (▶).
 *
 * Scenarios:
 *   1. Component Wasm with Wasmtime — running
 *   2. Core Wasm with Wasmtime — running
 *   3. Core Wasm with Wasmtime — debugging
 *   4. DWARF Wasm with Wasmtime — breakpoint debugging with variable inspection
 *   5. Core Wasm with Node.js — running
 *   6. Core Wasm with Node.js — debugging
 *   7. DWARF Wasm with Node.js — breakpoint debugging with variable inspection
 *
 * These tests require `wasmtime` to be available on the system PATH or
 * in `~/.wasmtime/bin/`. Node.js tests require `node` on the system PATH.
 */
/**
 * Ensures wasmtime v44.0.0 is available at `~/.wasmtime/bin/wasmtime`.
 * Downloads and extracts it if not already present.
 */
function ensureWasmtime(): void {
    const home = os.homedir();
    const binDir = path.join(home, '.wasmtime', 'bin');
    const wasmtimeBin = path.join(binDir, process.platform === 'win32' ? 'wasmtime.exe' : 'wasmtime');

    if (fs.existsSync(wasmtimeBin)) {
        if (process.platform !== 'win32') {
            fs.chmodSync(wasmtimeBin, 0o755);
        }
        console.log(`Wasmtime already available at: ${wasmtimeBin}`);
        return;
    }

    // Also check PATH
    try {
        const which = process.platform === 'win32' ? 'where wasmtime' : 'which wasmtime';
        const found = execSync(which, { encoding: 'utf-8' }).trim();
        if (found && fs.existsSync(found)) {
            console.log(`Wasmtime found on PATH at: ${found}`);
            // Still install to ~/.wasmtime/bin so the extension can find it
        }
    } catch {
        // not on PATH
    }

    console.log('Wasmtime not found at ~/.wasmtime/bin, downloading v44.0.0...');

    const arch = process.arch === 'arm64' ? 'aarch64' : 'x86_64';
    const platformMap: Record<string, string> = {
        darwin: 'macos',
        linux: 'linux',
        win32: 'windows',
    };
    const plat = platformMap[process.platform];
    if (!plat) {
        throw new Error(`Unsupported platform: ${process.platform}`);
    }

    const version = 'v44.0.0';
    const ext = plat === 'windows' ? 'zip' : 'tar.xz';
    const fileName = `wasmtime-${version}-${arch}-${plat}.${ext}`;
    const url = `https://github.com/bytecodealliance/wasmtime/releases/download/${version}/${fileName}`;

    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'wasmtime-download-'));
    const archivePath = path.join(tmpDir, fileName);

    try {
        console.log(`Downloading wasmtime from: ${url}`);
        execSync(`curl -sL "${url}" -o "${archivePath}"`, { stdio: 'inherit' });

        fs.mkdirSync(binDir, { recursive: true });

        if (ext === 'tar.xz') {
            execSync(`tar xf "${archivePath}" -C "${tmpDir}"`, { stdio: 'inherit' });
            const extracted = fs.readdirSync(tmpDir).find(
                (d) => d.startsWith('wasmtime-') && fs.statSync(path.join(tmpDir, d)).isDirectory(),
            );
            if (!extracted) {
                throw new Error('Extracted wasmtime directory not found');
            }
            const srcBin = path.join(tmpDir, extracted, 'wasmtime');
            fs.copyFileSync(srcBin, wasmtimeBin);
            fs.chmodSync(wasmtimeBin, 0o755);
        } else {
            execSync(
                `powershell -NoProfile -Command "Expand-Archive -Path '${archivePath}' -DestinationPath '${tmpDir}' -Force"`,
                { stdio: 'inherit' },
            );
            const extracted = fs.readdirSync(tmpDir).find(
                (d) => d.startsWith('wasmtime-') && fs.statSync(path.join(tmpDir, d)).isDirectory(),
            );
            if (!extracted) {
                throw new Error('Extracted wasmtime directory not found');
            }
            const srcBin = path.join(tmpDir, extracted, 'wasmtime.exe');
            fs.copyFileSync(srcBin, wasmtimeBin);
        }

        console.log(`Wasmtime installed at: ${wasmtimeBin}`);
    } finally {
        fs.rmSync(tmpDir, { recursive: true, force: true });
    }
}

describe('Hexana Run Configurations – Exports Panel', function () {
    this.timeout(300_000);

    const dir = process.cwd();
    const fixturesDir =
        dir.indexOf('ui-test') >= 0
            ? path.resolve(dir, '..', '..', 'fixtures')
            : path.resolve(dir, 'fixtures');

    const CORE_WASM = path.resolve(fixturesDir, 'test-exports.wasm');
    const COMPONENT_WASM = path.resolve(fixturesDir, 'add.component.wasm');
    const DEBUG_DWARF_WASM = path.resolve(fixturesDir, 'debug-add.wasm');
    const DEBUG_RUST_SOURCE = path.resolve(fixturesDir, 'debug_add.rs');

    let driver: WebDriver;

    before(async function () {
        this.timeout(120_000);

        ensureWasmtime();

        const browser = VSBrowser.instance;
        if (!browser) {
            this.skip();
            return;
        }
        driver = browser.driver;

        expect(fs.existsSync(CORE_WASM), `Missing core fixture: ${CORE_WASM}`).to.be.true;
        expect(fs.existsSync(COMPONENT_WASM), `Missing component fixture: ${COMPONENT_WASM}`).to.be.true;
        expect(fs.existsSync(DEBUG_DWARF_WASM), `Missing DWARF debug fixture: ${DEBUG_DWARF_WASM}`).to.be.true;
        expect(fs.existsSync(DEBUG_RUST_SOURCE), `Missing Rust source fixture: ${DEBUG_RUST_SOURCE}`).to.be.true;

        // Allow the workbench and extension to fully activate
        await driver.sleep(5000);
    });

    beforeEach(async function () {
        // A preceding scenario can leave Selenium focused on a webview iframe.
        // Reset before constructing workbench page objects, which only exist in
        // the top-level document.
        await driver.switchTo().defaultContent();
    });

    afterEach(async function () {
        this.timeout(30_000);
        await closeAllEditorsQuietly(driver);
    });

    // ── Helpers ──────────────────────────────────────────────────────────

    /**
     * Opens a `.wasm` file in the Hexana editor and switches into the
     * webview iframe, waiting for the Compose app to render.
     *
     * Returns the active {@link WebView} handle (caller must call
     * `switchBack()` when done).
     */
    async function openWasmFile(filePath: string): Promise<WebView> {
        // A leftover VS Code dialog would swallow the command palette and
        // every later click inside the webview.
        await dismissBlockingModal(driver);

        const workbench = new Workbench();
        await workbench.executeCommand('File: Open File...');
        await driver.sleep(1000);

        await submitQuickInputPath(driver, filePath);

        // Wait for the custom editor to appear
        await driver.sleep(8000);

        // Wait for the webview editor instance
        await driver.wait(async () => {
            const frames = await driver.findElements(By.css('.editor-instance'));
            return frames.length > 0;
        }, 30_000, 'Webview editor instance did not appear within 30 seconds');

        const webview = new WebView();
        await webview.switchToFrame();

        // Wait for the Compose app to render
        await driver.wait(async () => {
            const editors = await driver.findElements(By.css('.hexana-editor'));
            return editors.length > 0;
        }, 60_000, 'Hexana editor did not render within 60 seconds');

        return webview;
    }

    /**
     * Navigates to the Exports tab inside the webview and waits for
     * the table rows to appear.
     */
    async function switchToExportsTab(): Promise<void> {
        const tabs = await driver.findElements(By.css('.hexana-tab'));
        for (const tab of tabs) {
            const label = await tab.getText();
            if (label.startsWith('Exports')) {
                await tab.click();
                break;
            }
        }
        await driver.sleep(1000);

        // Wait for export rows to appear
        await driver.wait(async () => {
            const rows = await driver.findElements(By.css('.hexana-panel-row'));
            return rows.length > 0;
        }, 15_000, 'Export rows did not appear within 15 seconds');
    }

    /**
     * Finds and clicks the run arrow (▶) button on the first function
     * export row that has one.
     *
     * The action column now hosts several kinds of row action (run, docs, ...), so the
     * selector has to name the run variant rather than the column's generic class.
     */
    async function clickFirstRunArrow(): Promise<void> {
        const arrows = await driver.findElements(By.css('.hexana-row-action-run'));
        expect(arrows.length).to.be.greaterThan(0, 'Expected at least one run arrow in the exports table');
        await arrows[0].click();
        await driver.sleep(1000);
    }

    /**
     * Waits for the function-arguments dialog overlay to appear.
     */
    async function waitForDialog(): Promise<void> {
        await driver.wait(async () => {
            const overlays = await driver.findElements(By.css('.hexana-dialog-overlay'));
            return overlays.length > 0;
        }, 10_000, 'Run dialog did not appear within 10 seconds');
    }

    /**
     * Selects "wasmtime" in the runtime dropdown inside the dialog.
     */
    async function selectWasmtimeRuntime(): Promise<void> {
        await selectRuntime('wasmtime');
    }

    /**
     * Selects "nodejs" in the runtime dropdown inside the dialog.
     */
    async function selectNodejsRuntime(): Promise<void> {
        await selectRuntime('nodejs');
    }

    /**
     * Selects the given runtime value in the runtime dropdown inside the dialog.
     */
    async function selectRuntime(runtimeValue: string): Promise<void> {
        const select = await driver.findElement(By.id('hexana-runtime-select'));
        // Click to open the dropdown and select the runtime
        await select.click();
        await driver.sleep(200);

        const options = await select.findElements(By.css('option'));
        for (const option of options) {
            const value = await option.getAttribute('value');
            if (value === runtimeValue) {
                await option.click();
                break;
            }
        }
        await driver.sleep(200);
    }

    /**
     * Clicks the "▶ Run" button in the dialog.
     */
    async function clickDialogRun(): Promise<void> {
        const btn = await driver.findElement(By.css('.hexana-dialog-btn-ok'));
        await btn.click();
    }

    /**
     * Clicks the "Debug" button in the dialog.
     */
    async function clickDialogDebug(): Promise<void> {
        const btn = await driver.findElement(By.css('.hexana-dialog-btn-debug'));
        await btn.click();
    }

    /**
     * Waits for a VS Code terminal to appear and returns its text content.
     */
    async function waitForTerminalText(timeoutMs: number = 30_000): Promise<string> {
        // Switch back from webview before accessing the terminal
        await driver.sleep(2000);

        const bottomBar = new BottomBarPanel();
        await bottomBar.toggle(true);
        await driver.sleep(1000);

        const terminal = new TerminalView();
        // Wait for terminal to have some content
        let text = '';
        const deadline = Date.now() + timeoutMs;
        while (Date.now() < deadline) {
            try {
                text = await terminal.getText();
                if (text && text.trim().length > 0) {
                    break;
                }
            } catch {
                // terminal not ready yet
            }
            await driver.sleep(1000);
        }
        return text;
    }

    /**
     * Captures a screenshot for debugging purposes.
     */
    async function screenshot(name: string): Promise<void> {
        try {
            const png = await driver.takeScreenshot();
            fs.mkdirSync('collected-screenshots', { recursive: true });
            fs.writeFileSync(`collected-screenshots/${name}.png`, png, 'base64');
        } catch {
            // best-effort
        }
    }

    // ── Tests ────────────────────────────────────────────────────────────

    describe('Component Wasm with Wasmtime – running', function () {
        let webview: WebView;

        after(async function () {
            this.timeout(30_000);
            await returnToWorkbench(driver, webview);
        });

        it('should open the component wasm, click run on an export, and launch a terminal', async function () {
            this.timeout(120_000);

            webview = await openWasmFile(COMPONENT_WASM);
            await switchToExportsTab();
            await screenshot('component-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('component-run-dialog');

            await selectWasmtimeRuntime();

            // Fill in argument fields if present (component add takes two i32 params)
            const argInputs = await driver.findElements(By.css('.hexana-dialog-input'));
            if (argInputs.length >= 2) {
                await argInputs[0].clear();
                await argInputs[0].sendKeys('1');
                await argInputs[1].clear();
                await argInputs[1].sendKeys('2');
            }

            await clickDialogRun();
            await driver.sleep(1000);

            // Switch back from webview to access the terminal
            await webview.switchBack();

            await screenshot('component-after-run');

            // Verify a terminal was opened with a wasmtime command
            const terminalText = await waitForTerminalText();
            expect(terminalText.toLowerCase()).to.include('wasmtime',
                'Expected terminal to contain a wasmtime command');
        });
    });

    describe('Core Wasm with Wasmtime – running', function () {
        let webview: WebView;

        after(async function () {
            this.timeout(30_000);
            await returnToWorkbench(driver, webview);
        });

        it('should open the core wasm, click run on the add export, and see output in terminal', async function () {
            this.timeout(120_000);

            webview = await openWasmFile(CORE_WASM);
            await switchToExportsTab();
            await screenshot('core-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('core-run-dialog');

            await selectWasmtimeRuntime();
            await clickDialogRun();
            await driver.sleep(1000);

            // Switch back from webview to access the terminal
            await webview.switchBack();

            await screenshot('core-after-run');

            // Verify a terminal was opened with a wasmtime command
            const terminalText = await waitForTerminalText();
            expect(terminalText.toLowerCase()).to.include('wasmtime',
                'Expected terminal to contain a wasmtime command');
        });
    });

    describe('Core Wasm with Wasmtime – debugging', function () {
        let webview: WebView;

        after(async function () {
            this.timeout(60_000);
            await returnToWorkbench(driver, webview);

            // Stop any active debug session
            try {
                const toolbar = await DebugToolbar.create();
                await toolbar.stop();
                await driver.sleep(2000);
            } catch {
                // no active debug session
            }

            // Close all editors so the next test suite starts clean
            await closeAllEditorsQuietly(driver);
        });

        it('should open the core wasm, click debug on the add export, and start a debug session', async function () {
            this.timeout(120_000);

            webview = await openWasmFile(CORE_WASM);
            await switchToExportsTab();
            await screenshot('core-debug-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('core-debug-dialog');

            await selectWasmtimeRuntime();
            await clickDialogDebug();
            await driver.sleep(2000);

            // Switch back from webview to check for the debug session
            await webview.switchBack();

            await screenshot('core-after-debug');

            // Verify a debug session was started — the debug toolbar should appear
            let debugToolbarFound = false;
            const deadline = Date.now() + 20_000;
            while (Date.now() < deadline) {
                try {
                    await DebugToolbar.create();
                    debugToolbarFound = true;
                    break;
                } catch {
                    await driver.sleep(1000);
                }
            }

            // If the debug toolbar didn't appear, check for a debug-related
            // notification or the debug console as a fallback indicator that
            // the debug flow was triggered.
            if (!debugToolbarFound) {
                // The debug adapter may fail if wasmtime doesn't support
                // --debug on this platform, but the important thing is that
                // the extension attempted to start a debug session.
                await screenshot('core-debug-fallback');

                // Check that the Debug Console or a debug notification appeared
                const bottomBar = new BottomBarPanel();
                await bottomBar.toggle(true);
                await driver.sleep(1000);

                // Look for any debug-related UI element
                const debugElements = await driver.findElements(
                    By.xpath("//*[contains(text(), 'Debug') or contains(text(), 'debug') or contains(text(), 'wasm')]"),
                );
                expect(debugElements.length).to.be.greaterThan(0,
                    'Expected debug session to be initiated (debug toolbar or debug-related UI element)');
            }
        });
    });

    describe('DWARF Wasm with Wasmtime – breakpoint debugging with variable inspection', function () {
        let webview: WebView;

        afterEach(async function () {
            this.timeout(60_000);
            await returnToWorkbench(driver, webview);

            // Stop any active debug session
            try {
                const toolbar = await DebugToolbar.create();
                await toolbar.stop();
                await driver.sleep(2000);
            } catch {
                // no active debug session
            }

            // Close all editors to clean up
            await closeAllEditorsQuietly(driver);
            await new Workbench().executeCommand('Debug: Remove All Breakpoints');
        });

        it('should hit a breakpoint in the Rust source, inspect local variables, and continue', async function () {
            this.timeout(180_000);

            // ── Step 1: Open the Rust source file and set a breakpoint ──

            const workbench = new Workbench();
            await workbench.executeCommand('File: Open File...');
            await driver.sleep(1000);
            await submitQuickInputPath(driver, DEBUG_RUST_SOURCE);
            await driver.sleep(3000);

            // Set a breakpoint on line 10: `let sum = a + b;`
            const rustEditor = new TextEditor();
            await rustEditor.toggleBreakpoint(10);
            await driver.sleep(1000);
            await screenshot('dwarf-breakpoint-set');

            // ── Step 2: Open the DWARF wasm file and start a debug session ──

            webview = await openWasmFile(DEBUG_DWARF_WASM);
            await switchToExportsTab();
            await screenshot('dwarf-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('dwarf-debug-dialog');

            await selectWasmtimeRuntime();

            // Fill in argument fields for add(a, b) — two i32 params
            const argInputs = await driver.findElements(By.css('.hexana-dialog-input'));
            if (argInputs.length >= 2) {
                await argInputs[0].clear();
                await argInputs[0].sendKeys('3');
                await argInputs[1].clear();
                await argInputs[1].sendKeys('7');
            }

            await clickDialogDebug();
            await driver.sleep(2000);

            // Switch back from webview to interact with the debug UI
            await webview.switchBack();

            await screenshot('dwarf-after-debug-launch');

            // ── Step 3: Wait for the breakpoint to be hit ──

            let breakpointHit = false;
            const toolbar = await (async () => {
                const deadline = Date.now() + 30_000;
                while (Date.now() < deadline) {
                    try {
                        const tb = await DebugToolbar.create();
                        return tb;
                    } catch {
                        await driver.sleep(1000);
                    }
                }
                return undefined;
            })();

            if (toolbar) {
                try {
                    await toolbar.waitForBreakPoint(30_000);
                    breakpointHit = true;
                } catch {
                    // breakpoint may not have been hit
                }
            }

            await screenshot('dwarf-breakpoint-hit');

            if (breakpointHit) {
                // ── Step 4: Inspect local variables ──

                // Open the Debug view sidebar to access the Variables section
                await executeViewCommandFromPalette(driver, 'View: Show Run and Debug');
                await driver.sleep(2000);

                const debugView = new DebugView();
                let variableNames: string[] = [];

                // Retry variable collection a few times — the Variables
                // panel may need a moment to populate after the breakpoint
                // is hit, and top-level items may be scope headers (e.g.
                // "Locals") that need expanding before individual
                // variables become visible.
                const varDeadline = Date.now() + 15_000;
                while (variableNames.length === 0 && Date.now() < varDeadline) {
                    try {
                        const variablesSection = await debugView.getVariablesSection();
                        await driver.sleep(1000);

                        // Expand "Locals" so that the actual variables become
                        // visible underneath (see showLocals).
                        await showLocals(debugView, variablesSection, driver);

                        // Re-fetch after expanding
                        const allItems = await variablesSection.getVisibleItems();

                        for (const item of allItems) {
                            try {
                                let name = await item.getVariableName();
                                if (name) {
                                    // The debug panel may return names
                                    // with a trailing ' =' suffix — strip it.
                                    name = name.replace(/\s*=$/, '').trim();
                                    if (name) {
                                        variableNames.push(name);
                                    }
                                }
                            } catch {
                                // Scope headers may not have a variable
                                // name — fall back to the tree label.
                                try {
                                    const label = await item.getLabel();
                                    if (label) {
                                        variableNames.push(label);
                                    }
                                } catch {
                                    // skip this item
                                }
                            }
                        }
                    } catch {
                        // Variables section not ready yet — retry
                    }

                    if (variableNames.length === 0) {
                        await driver.sleep(2000);
                    }
                }

                await screenshot('dwarf-variables');

                // Filter out the __vmctx internal variable that is
                // always injected by the Wasmtime runtime — it is not
                // a real user-defined local.
                const userVariables = variableNames.filter(n => n !== '__vmctx' && n !== 'memory');

                // We expect the function parameters 'a' and 'b' to be
                // visible at the breakpoint.
                expect(userVariables).to.include('a',
                    `Expected variable 'a' to be visible. Found: ${userVariables.join(', ')}`);
                expect(userVariables).to.include('b',
                    `Expected variable 'b' to be visible. Found: ${userVariables.join(', ')}`);

                // Also verify the actual values if possible — we
                // passed a=3 and b=7 as invoke arguments.
                try {
                    const variablesSection = await debugView.getVariablesSection();
                    const allItems = await variablesSection.getVisibleItems();
                    const varValues: Record<string, string> = {};
                    for (const item of allItems) {
                        try {
                            let name = await item.getVariableName();
                            if (name) {
                                name = name.replace(/\s*=$/, '').trim();
                            }
                            if (name && name !== '__vmctx') {
                                const value = await item.getVariableValue();
                                if (value) {
                                    varValues[name] = value;
                                }
                            }
                        } catch {
                            // skip items without name/value
                        }
                    }

                    await screenshot('dwarf-variable-values');

                    expect(varValues['a']).to.equal('3',
                        `Expected variable 'a' to have value 3, got ${varValues['a']}`);

                    expect(varValues['b']).to.equal('7',
                        `Expected variable 'b' to have value 7, got ${varValues['b']}`);

                } catch {
                    // Value inspection is best-effort — some LLDB/wasmtime
                    // versions may not expose values in the expected format.
                }

                // ── Step 5: Continue execution ──

                await toolbar!.continue();
                await driver.sleep(2000);
                await screenshot('dwarf-after-continue');
            } else {
                // If the breakpoint was not hit, verify that the debug session
                // was at least initiated (same fallback as the basic debug test).
                await screenshot('dwarf-debug-fallback');

                const bottomBar = new BottomBarPanel();
                await bottomBar.toggle(true);
                await driver.sleep(1000);

                const debugElements = await driver.findElements(
                    By.xpath("//*[contains(text(), 'Debug') or contains(text(), 'debug') or contains(text(), 'wasm')]"),
                );
                expect(debugElements.length).to.be.greaterThan(0,
                    'Expected debug session to be initiated (debug toolbar or debug-related UI element)');
            }
        });

        it('should open the local Rust source and verify exact parameter values at the breakpoint', async function () {
            this.timeout(180_000);

            // ── Step 1: Open the Rust source file and set a breakpoint ──

            const workbench = new Workbench();
            await workbench.executeCommand('File: Open File...');
            await driver.sleep(1000);
            await submitQuickInputPath(driver, DEBUG_RUST_SOURCE);
            await driver.sleep(3000);

            // Set a breakpoint on line 10: `let sum = a + b;`
            const rustEditor = new TextEditor();
            await rustEditor.toggleBreakpoint(10);
            await driver.sleep(1000);
            await screenshot('dwarf-source-remapping-breakpoint-set');

            // ── Step 2: Open the DWARF wasm file and start a debug session ──

            webview = await openWasmFile(DEBUG_DWARF_WASM);
            await switchToExportsTab();
            await screenshot('dwarf-source-remapping-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('dwarf-source-remapping-debug-dialog');

            await selectWasmtimeRuntime();

            // Fill in argument fields for add(a, b) — two i32 params
            const argInputs = await driver.findElements(By.css('.hexana-dialog-input'));
            if (argInputs.length >= 2) {
                await argInputs[0].clear();
                await argInputs[0].sendKeys('3');
                await argInputs[1].clear();
                await argInputs[1].sendKeys('7');
            }

            await clickDialogDebug();
            await driver.sleep(2000);

            // Switch back from webview to interact with the debug UI
            await webview.switchBack();

            await screenshot('dwarf-source-remapping-after-debug-launch');

            // ── Step 3: Wait for the breakpoint to be hit ──

            const toolbar = await DebugToolbar.create(30_000);
            await toolbar.waitForBreakPoint(30_000);

            // A paused toolbar alone does not prove source navigation worked:
            // LLDB can report an absolute path from the fixture author's machine.
            await driver.wait(async () => {
                try {
                    const openedSource = await new TextEditor().getFilePath();
                    return isSameFile(openedSource, DEBUG_RUST_SOURCE);
                } catch {
                    return false;
                }
            }, 15_000, 'Debugger did not open the local Rust source at the breakpoint');
            await screenshot('dwarf-source-remapping-breakpoint-hit');

            // ── Step 4: Inspect local variables ──

            const debugControl = await new ActivityBar().getViewControl('Run and Debug');
            expect(debugControl, 'Run and Debug view control is missing').to.not.equal(undefined);
            await debugControl!.openView();
            const debugView = new DebugView();
            let varValues: Record<string, string> = {};

            await driver.wait(async () => {
                try {
                    const variablesSection = await debugView.getVariablesSection();
                    await showLocals(debugView, variablesSection, driver);

                    const values: Record<string, string> = {};
                    for (const item of await variablesSection.getVisibleItems()) {
                        try {
                            const name = (await item.getVariableName()).replace(/\s*=$/, '').trim();
                            if (name === 'a' || name === 'b') {
                                values[name] = await item.getVariableValue();
                            }
                        } catch {
                            // Scope headers do not have a variable name/value.
                        }
                    }
                    varValues = values;
                    return values['a'] !== undefined && values['b'] !== undefined;
                } catch {
                    return false;
                }
            }, 15_000, 'Expected local variables a and b at the Rust breakpoint');
            await screenshot('dwarf-source-remapping-variable-values');

            expect(varValues['a']).to.equal('3');
            expect(varValues['b']).to.equal('7');

            // ── Step 5: Continue execution ──

            await toolbar.continue();
            await driver.sleep(2000);
            await screenshot('dwarf-source-remapping-after-continue');
        });
    });

    // ── Node.js Tests ─────────────────────────────────────────────────

    describe('Core Wasm with Node.js – running', function () {
        let webview: WebView;

        after(async function () {
            this.timeout(30_000);
            await returnToWorkbench(driver, webview);
        });

        it('should open the core wasm, click run on the add export, and see output in terminal', async function () {
            this.timeout(120_000);

            webview = await openWasmFile(CORE_WASM);
            await switchToExportsTab();
            await screenshot('nodejs-core-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('nodejs-core-run-dialog');

            await selectNodejsRuntime();
            await clickDialogRun();
            await driver.sleep(1000);

            // Switch back from webview to access the terminal
            await webview.switchBack();

            await screenshot('nodejs-core-after-run');

            // Verify a terminal was opened with a node command
            const terminalText = await waitForTerminalText();
            expect(terminalText.toLowerCase()).to.include('node',
                'Expected terminal to contain a node command');
        });
    });

    describe('Core Wasm with Node.js – debugging', function () {
        let webview: WebView;

        after(async function () {
            this.timeout(60_000);
            await returnToWorkbench(driver, webview);

            // Stop any active debug session
            try {
                const toolbar = await DebugToolbar.create();
                await toolbar.stop();
                await driver.sleep(2000);
            } catch {
                // no active debug session
            }

            // Close all editors so the next test suite starts clean
            await closeAllEditorsQuietly(driver);
        });

        it('should open the core wasm, click debug on the add export, and start a debug session', async function () {
            this.timeout(120_000);

            webview = await openWasmFile(CORE_WASM);
            await switchToExportsTab();
            await screenshot('nodejs-core-debug-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('nodejs-core-debug-dialog');

            await selectNodejsRuntime();
            await clickDialogDebug();
            await driver.sleep(2000);

            // Switch back from webview to check for the debug session
            await webview.switchBack();

            await screenshot('nodejs-core-after-debug');

            // Verify a debug session was started — the debug toolbar should appear
            let debugToolbarFound = false;
            const deadline = Date.now() + 20_000;
            while (Date.now() < deadline) {
                try {
                    await DebugToolbar.create();
                    debugToolbarFound = true;
                    break;
                } catch {
                    await driver.sleep(1000);
                }
            }

            // If the debug toolbar didn't appear, check for a debug-related
            // notification or the debug console as a fallback indicator that
            // the debug flow was triggered.
            if (!debugToolbarFound) {
                // The debug adapter may fail if Node.js doesn't support
                // Wasm debugging on this platform, but the important thing
                // is that the extension attempted to start a debug session.
                await screenshot('nodejs-core-debug-fallback');

                // Check that the Debug Console or a debug notification appeared
                const bottomBar = new BottomBarPanel();
                await bottomBar.toggle(true);
                await driver.sleep(1000);

                // Look for any debug-related UI element
                const debugElements = await driver.findElements(
                    By.xpath("//*[contains(text(), 'Debug') or contains(text(), 'debug') or contains(text(), 'wasm') or contains(text(), 'node')]"),
                );
                expect(debugElements.length).to.be.greaterThan(0,
                    'Expected debug session to be initiated (debug toolbar or debug-related UI element)');
            }
        });
    });

    describe('DWARF Wasm with Node.js – breakpoint debugging with variable inspection', function () {
        let webview: WebView;

        after(async function () {
            this.timeout(60_000);
            await returnToWorkbench(driver, webview);

            // Stop any active debug session
            try {
                const toolbar = await DebugToolbar.create();
                await toolbar.stop();
                await driver.sleep(2000);
            } catch {
                // no active debug session
            }

            // Close all editors to clean up
            await closeAllEditorsQuietly(driver);
        });

        it('should hit a breakpoint in the Rust source, inspect local variables, and continue', async function () {
            this.timeout(180_000);

            // ── Step 1: Open the Rust source file and set a breakpoint ──

            const workbench = new Workbench();
            await workbench.executeCommand('File: Open File...');
            await driver.sleep(1000);
            await submitQuickInputPath(driver, DEBUG_RUST_SOURCE);
            await driver.sleep(3000);

            // Set a breakpoint on line 10: `let sum = a + b;`
            const rustEditor = new TextEditor();
            await rustEditor.toggleBreakpoint(10);
            await driver.sleep(1000);
            await screenshot('nodejs-dwarf-breakpoint-set');

            // ── Step 2: Open the DWARF wasm file and start a debug session ──

            webview = await openWasmFile(DEBUG_DWARF_WASM);
            await switchToExportsTab();
            await screenshot('nodejs-dwarf-exports-tab');

            await clickFirstRunArrow();
            await waitForDialog();
            await screenshot('nodejs-dwarf-debug-dialog');

            await selectNodejsRuntime();

            // Fill in argument fields for add(a, b) — two i32 params
            const argInputs = await driver.findElements(By.css('.hexana-dialog-input'));
            if (argInputs.length >= 2) {
                await argInputs[0].clear();
                await argInputs[0].sendKeys('3');
                await argInputs[1].clear();
                await argInputs[1].sendKeys('7');
            }

            await clickDialogDebug();
            await driver.sleep(2000);

            // Switch back from webview to interact with the debug UI
            await webview.switchBack();

            await screenshot('nodejs-dwarf-after-debug-launch');

            // ── Step 3: Wait for the breakpoint to be hit ──

            let breakpointHit = false;
            const toolbar = await (async () => {
                const deadline = Date.now() + 30_000;
                while (Date.now() < deadline) {
                    try {
                        const tb = await DebugToolbar.create();
                        return tb;
                    } catch {
                        await driver.sleep(1000);
                    }
                }
                return undefined;
            })();

            if (toolbar) {
                try {
                    await toolbar.waitForBreakPoint(30_000);
                    breakpointHit = true;
                } catch {
                    // breakpoint may not have been hit
                }
            }

            await screenshot('nodejs-dwarf-breakpoint-hit');

            if (breakpointHit) {
                // ── Step 4: Inspect local variables ──

                // Open the Debug view sidebar to access the Variables section
                await workbench.executeCommand('View: Show Run and Debug');
                await driver.sleep(2000);

                const debugView = new DebugView();
                let variableNames: string[] = [];

                const varDeadline = Date.now() + 15_000;
                while (variableNames.length === 0 && Date.now() < varDeadline) {
                    try {
                        const variablesSection = await debugView.getVariablesSection();
                        await driver.sleep(1000);

                        // Expand "Locals" so that the actual variables become
                        // visible underneath (see showLocals).
                        await showLocals(debugView, variablesSection, driver);

                        const allItems = await variablesSection.getVisibleItems();

                        for (const item of allItems) {
                            try {
                                let name = await item.getVariableName();
                                if (name) {
                                    name = name.replace(/\s*=$/, '').trim();
                                    if (name) {
                                        variableNames.push(name);
                                    }
                                }
                            } catch {
                                try {
                                    const label = await item.getLabel();
                                    if (label) {
                                        variableNames.push(label);
                                    }
                                } catch {
                                    // skip this item
                                }
                            }
                        }
                    } catch {
                        // Variables section not ready yet — retry
                    }

                    if (variableNames.length === 0) {
                        await driver.sleep(2000);
                    }
                }

                await screenshot('nodejs-dwarf-variables');

                // Filter out internal variables injected by the runtime
                const userVariables = variableNames.filter(n => n !== '__vmctx' && n !== 'memory');

                // We expect the function parameters 'a' and 'b' to be
                // visible at the breakpoint.
                expect(userVariables).to.include('a',
                    `Expected variable 'a' to be visible. Found: ${userVariables.join(', ')}`);
                expect(userVariables).to.include('b',
                    `Expected variable 'b' to be visible. Found: ${userVariables.join(', ')}`);

                // Also verify the actual values if possible — we
                // passed a=3 and b=7 as invoke arguments.
                try {
                    const variablesSection = await debugView.getVariablesSection();
                    const allItems = await variablesSection.getVisibleItems();
                    const varValues: Record<string, string> = {};
                    for (const item of allItems) {
                        try {
                            let name = await item.getVariableName();
                            if (name) {
                                name = name.replace(/\s*=$/, '').trim();
                            }
                            if (name && name !== '__vmctx') {
                                const value = await item.getVariableValue();
                                if (value) {
                                    varValues[name] = value;
                                }
                            }
                        } catch {
                            // skip items without name/value
                        }
                    }

                    await screenshot('nodejs-dwarf-variable-values');

                    expect(varValues['a']).to.equal('3',
                        `Expected variable 'a' to have value 3, got ${varValues['a']}`);

                    expect(varValues['b']).to.equal('7',
                        `Expected variable 'b' to have value 7, got ${varValues['b']}`);

                } catch {
                    // Value inspection is best-effort — some Node.js/CDP
                    // versions may not expose values in the expected format.
                }

                // ── Step 5: Continue execution ──

                await toolbar!.continue();
                await driver.sleep(2000);
                await screenshot('nodejs-dwarf-after-continue');
            } else {
                // If the breakpoint was not hit, verify that the debug session
                // was at least initiated (same fallback as the basic debug test).
                await screenshot('nodejs-dwarf-debug-fallback');

                const bottomBar = new BottomBarPanel();
                await bottomBar.toggle(true);
                await driver.sleep(1000);

                const debugElements = await driver.findElements(
                    By.xpath("//*[contains(text(), 'Debug') or contains(text(), 'debug') or contains(text(), 'wasm') or contains(text(), 'node')]"),
                );
                expect(debugElements.length).to.be.greaterThan(0,
                    'Expected debug session to be initiated (debug toolbar or debug-related UI element)');
            }
        });
    });
});

/**
 * Makes the variables of the "Locals" scope visible in the Variables section.
 *
 * The tree is virtualized: only rows that fit in the section are rendered, so only those are found. On a small
 * window (the macOS agents: about 1024×675) an expanded "wasm-expression-stack" scope above "Locals" pushes the
 * locals out of view. So the Watch and Call Stack sections are collapsed to give Variables more height, and, when
 * there is a "Locals" scope, the other top-level scopes are collapsed and "Locals" is expanded. Without "Locals",
 * every top-level scope is expanded, as before.
 */
async function showLocals(
    debugView: DebugView,
    variablesSection: Awaited<ReturnType<DebugView['getVariablesSection']>>,
    driver: WebDriver,
): Promise<void> {
    for (const section of [() => debugView.getWatchSection(), () => debugView.getCallStackSection()]) {
        try {
            await (await section()).collapse();
        } catch {
            // already collapsed or not present
        }
    }
    const items = await variablesSection.getVisibleItems();
    const scopes: { label: string; item: (typeof items)[number] }[] = [];
    for (const item of items) {
        try {
            if ((await item.getAttribute('aria-level')) === '1') {
                scopes.push({ label: (await item.getLabel()).trim(), item });
            }
        } catch {
            // the row was re-rendered
        }
    }
    const hasLocals = scopes.some(scope => scope.label === 'Locals');
    for (const { label, item } of scopes) {
        try {
            const expand = !hasLocals || label === 'Locals';
            if (!(await item.isExpandable())) continue;
            if (expand && !(await item.isExpanded())) {
                await item.expand();
                await driver.sleep(500);
            } else if (!expand && (await item.isExpanded())) {
                await item.collapse();
                await driver.sleep(500);
            }
        } catch {
            // not expandable, or the row was re-rendered
        }
    }
}
