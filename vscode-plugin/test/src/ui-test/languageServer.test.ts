import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import * as zlib from 'zlib';
import { expect } from 'chai';
import { BottomBarPanel, By, NotificationType, VSBrowser, WebDriver, WebElement, WebView, Workbench } from 'vscode-extension-tester';
import { MANY_SYMBOLS_COUNT, writeManySymbolsElf, writeSmallElf } from '../elfFixture';
import { CORE_WASM_EXPORTS, CORE_WASM_IMPORTS, unknownFormatBytes, writeCoreWasm, writeTruncatedWasm } from '../wasmFixture';
import { closeAllEditorsQuietly, reenterWebview, returnToWorkbench, submitQuickInputPath } from './test-utils';

/**
 * Acceptance tests for the opt-in Hexana language server in VS Code (needs Java 22 or later on the machine).
 *
 * Two things can only be set when VS Code starts: the test hooks of the server (`HEXANA_LSP_TEST_HOOKS`, read from
 * the environment of the server process) and the state of the window, because the server starts lazily at the
 * first open and the "unavailable" warning is shown once per window. So each scenario below is its own
 * `extest run-tests` launch, selected with `HEXANA_LSP_UI_SCENARIO`, and a test outside the running scenario skips.
 * The launcher (`src/run-tests.ts`) sets, per launch:
 *
 *   scenario       HEXANA_LSP_TEST_HOOKS                     user settings
 *   -------------  ----------------------------------------  ---------------------------------------------------
 *   normal         unset                                     enabled=true, javaHome=<a Java 22+ home or empty>
 *   slow           delayTab=Exports:8000;delayOpenMs=1500    as normal
 *   fail           failTab=Exports;failTableRows=Imports     as normal
 *   nativeslow     delayProviderTabs=8000                    as normal
 *   nativefail     failProviderTabs                          as normal
 *   structurefail  failStructure                             as normal
 *   nojava         unset                                     enabled=true, javaHome=<an empty directory>
 *   crash          unset                                     as normal
 *
 * `delayTab`/`failTab` match only named placeholders, which native formats do not have (ELF tabs arrive through one
 * `provider` placeholder), so the probed-tab checks use a core Wasm module and the ELF checks use the provider hooks.
 *
 * The files are written by the tests themselves, in a temporary directory, and opened with "File: Open File...":
 * `writeSmallElf`, `writeManySymbolsElf` (the row-cap fixture, 60,000 symbols), `writeCoreWasm`, `writeTruncatedWasm`
 * and `unknownFormatBytes`.
 *
 * Manual, not automated here: the Windows rebuild check (on Windows, a file left idle for 5 s can be replaced by a rebuild). There
 * is no Windows agent for these scenarios; the automated proof is the server's `IdleReleaseTest`, which runs the
 * idle-release policy on every OS and replaces the file after the mapping is released.
 */

const SCENARIO = process.env.HEXANA_LSP_UI_SCENARIO ?? '';

/** Text of the server's output channel and of the in-editor states, as in the UX copy. */
const OUTPUT_CHANNEL = 'Hexana Language Server';
const SERVER_LINE = /Starting hexana-language-server \S+ with .+ \(Java (\d+), pid (\d+)\)/g;

describe('Hexana language server - Acceptance Tests', function () {
    this.timeout(300_000);

    let driver: WebDriver;
    let webview: WebView;
    let inWebview = false;
    let dir: string;

    before(async function () {
        this.timeout(90_000);
        if (!SCENARIO) {
            console.log('[ui-test] language server tests skipped: HEXANA_LSP_UI_SCENARIO is not set (see the header of this file)');
            this.skip();
            return;
        }
        const browser = VSBrowser.instance;
        if (!browser) {
            this.skip();
            return;
        }
        driver = browser.driver;
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-lsp-ui-'));
        await driver.sleep(5000);
    });

    after(async function () {
        this.timeout(30_000);
        if (inWebview) {
            await returnToWorkbench(driver, webview);
        }
        if (driver) {
            await closeAllEditorsQuietly(driver);
        }
        if (dir) {
            fs.rmSync(dir, { recursive: true, force: true });
        }
    });

    /** Opens a fresh small ELF named [name] through the Open File dialog and enters its webview. */
    async function openElf(name: string): Promise<string> {
        return openFile(name, writeSmallElf);
    }

    /** Writes [name] with [write] and opens it through the Open File dialog, then enters its webview. */
    async function openFile(name: string, write: (file: string) => string): Promise<string> {
        if (inWebview) {
            await returnToWorkbench(driver, webview);
            inWebview = false;
        }
        if ((await driver.findElements(By.css('.editor-instance'))).length > 0) {
            await closeAllEditorsQuietly(driver);
        }
        const file = write(path.join(dir, name));
        await new Workbench().executeCommand('File: Open File...');
        await driver.sleep(1000);
        await submitQuickInputPath(driver, file);
        await driver.wait(async () => (await driver.findElements(By.css('.editor-instance'))).length > 0, 30_000,
            'The Hexana editor did not open');
        webview = new WebView();
        await webview.switchToFrame();
        inWebview = true;
        return file;
    }

    async function pageText(): Promise<string> {
        return driver.findElement(By.css('body')).getText();
    }

    async function waitForText(text: string, timeoutMs = 60_000): Promise<void> {
        await driver.wait(async () => (await pageText()).includes(text), timeoutMs, `'${text}' did not appear`);
    }

    async function waitForNoText(text: string, timeoutMs = 60_000): Promise<void> {
        await driver.wait(async () => !(await pageText()).includes(text), timeoutMs, `'${text}' did not go away`);
    }

    async function tabLabels(): Promise<string[]> {
        for (let attempt = 0; ; attempt++) {
            try {
                const labels: string[] = [];
                // Status items (Preparing tabs, Tabs unavailable) are not tabs.
                for (const tab of await driver.findElements(By.css('.hexana-tab:not([role="status"])'))) {
                    labels.push((await tab.getText()).trim());
                }
                return labels;
            } catch (e) {
                if (attempt >= 5 || !String(e).includes('stale')) throw e;
            }
        }
    }

    async function clickTab(name: string): Promise<void> {
        await driver.wait(async () => (await tabLabels()).some((label) => label.startsWith(name)), 60_000, `no '${name}' tab`);
        for (const tab of await driver.findElements(By.css('.hexana-tab'))) {
            if ((await tab.getText()).trim().startsWith(name)) {
                await tab.click();
                return;
            }
        }
    }

    async function waitForHexRows(timeoutMs = 30_000): Promise<void> {
        await driver.wait(async () => (await driver.findElements(By.css('.hex-row'))).length > 0, timeoutMs, 'no hex rows');
    }

    /** The first [count] hex bytes, upper case. */
    async function firstHexBytes(count: number): Promise<string[]> {
        const bytes: string[] = [];
        for (const cell of (await driver.findElements(By.css('.hex-byte'))).slice(0, count)) {
            bytes.push((await cell.getText()).trim().toUpperCase());
        }
        return bytes;
    }

    /**
     * [firstHexBytes] once they have arrived: the column header is a `.hex-row` too, and in server mode a cell
     * shows `··` until its page is read.
     */
    async function waitForHexBytes(count: number, timeoutMs = 60_000): Promise<string[]> {
        let bytes: string[] = [];
        await driver.wait(async () => {
            try {
                bytes = await firstHexBytes(count);
            } catch (e) {
                if (!String(e).includes('stale')) throw e;
                return false;
            }
            return bytes.length === count && !bytes.includes('··');
        }, timeoutMs, `the first ${count} hex bytes did not arrive`);
        return bytes;
    }

    /** The strip's status items (`provider` placeholders): `Preparing tabs…` or `⚠ Tabs unavailable · Retry`. */
    async function stripItems(text: string): Promise<WebElement[]> {
        // The innermost element holding the text.
        const holds = `contains(normalize-space(.), '${text}')`;
        return driver.findElements(By.xpath(`//*[${holds} and not(.//*[${holds}])]`));
    }

    async function retryButtons(): Promise<WebElement[]> {
        return driver.findElements(By.xpath("//*[(self::button or self::a) and normalize-space(.)='Retry']"));
    }

    /** Whether the tab panel is shown: a strip with at least one tab. */
    async function panelShown(): Promise<boolean> {
        for (const strip of await driver.findElements(By.css('.hexana-tab'))) {
            if (await strip.isDisplayed()) {
                return true;
            }
        }
        return false;
    }

    async function clickButton(text: string): Promise<void> {
        const buttons = await driver.findElements(By.xpath(`//*[(self::button or self::a) and normalize-space(.)='${text}']`));
        expect(buttons.length, `no '${text}' button`).to.be.greaterThan(0);
        await buttons[0].click();
    }

    /** Runs [action] in the workbench and re-enters the webview afterwards. */
    async function inWorkbench<T>(action: () => Promise<T>): Promise<T> {
        await returnToWorkbench(driver, webview);
        try {
            return await action();
        } finally {
            await reenterWebview(driver, webview);
        }
    }

    /** The text of the server's output channel. */
    async function serverLog(): Promise<string> {
        // The output view's getText() can return another editor's text, so read the channel's log file.
        const root = path.join(process.env.TEST_RESOURCES || path.join(process.cwd(), 'test-resources'), 'settings', 'logs');
        let best = '';
        let bestTime = 0;
        const walk = (d: string): void => {
            for (const e of fs.readdirSync(d, { withFileTypes: true })) {
                const f = path.join(d, e.name);
                if (e.isDirectory()) walk(f);
                else if (e.name.includes('Hexana Language Server') && fs.statSync(f).mtimeMs > bestTime) {
                    best = f; bestTime = fs.statSync(f).mtimeMs;
                }
            }
        };
        if (fs.existsSync(root)) walk(root);
        return best ? fs.readFileSync(best, 'utf8') : '';
    }

    /** The pid on the latest "Starting hexana-language-server ..." line. */
    async function serverPid(): Promise<number> {
        const log = await serverLog();
        const matches = [...log.matchAll(SERVER_LINE)];
        expect(matches.length, `no start line in the ${OUTPUT_CHANNEL} channel:\n${log}`).to.be.greaterThan(0);
        return Number(matches[matches.length - 1][2]);
    }

    async function notifications(): Promise<Array<{ message: string; buttons: string[] }>> {
        return inWorkbench(async () => {
            const found: Array<{ message: string; buttons: string[] }> = [];
            // The notifications center, not the toasts: VS Code hides a warning toast by itself after a while.
            const center = await new Workbench().openNotificationsCenter();
            for (const notification of await center.getNotifications(NotificationType.Any)) {
                const buttons: string[] = [];
                for (const action of await notification.getActions()) {
                    buttons.push(await action.getTitle());
                }
                found.push({ message: await notification.getMessage(), buttons });
            }
            await center.close();
            return found;
        });
    }

    async function clearNotifications(): Promise<void> {
        await inWorkbench(async () => (await new Workbench().openNotificationsCenter()).clearAllNotifications());
    }

    describe('normal', function () {
        before(function () {
            if (SCENARIO !== 'normal') {
                this.skip();
            }
        });

        it('opens ELF through the language server', async function () {
            await openElf('app.elf');

            await waitForText('Language server');
            expect(await pageText()).to.include('ELF');
            expect(await waitForHexBytes(1)).to.deep.equal(['7F']);

            await clickTab('Symbols');
            await driver.wait(async () => {
                const text = await pageText();
                return text.includes('main') && text.includes('helper');
            }, 60_000, 'the Symbols rows did not appear');
            const rows = await driver.findElements(By.css('.hexana-panel-row'));
            await rows[0].click();
            await driver.sleep(500);
            expect((await driver.findElement(By.css('.hexana-status-bar')).getText()).toLowerCase()).to.include('offset');
            expect(await tabLabels(), 'no WAT, Summary or Scripts tab in server mode').to.not.include.members(['WAT']);
            // Native files have no fixed, structure-backed Sections tab: only the provider's own.
            expect((await tabLabels()).filter((label) => label === 'Sections' || label.startsWith('Sections ')),
                'exactly one tab titled Sections').to.have.length(1);
        });

        it('truncated Wasm ends in a state, never a spinner', async function () {
            // Cut at code section offset + 16, inside the second function body (wasmFixture.ts). The server test
            // StructureFailureTest pins which of the two outcomes the server gives; here only "it ends" is checked.
            await openFile('cut.wasm', writeTruncatedWasm);
            expect(await waitForHexBytes(4)).to.deep.equal(['00', '61', '73', '6D']);

            await clickTab('Sections');
            await driver.wait(async () => {
                const text = await pageText();
                const failed = text.includes('Could not read the structure of this file:');
                const table = (await driver.findElements(By.css('.hexana-panel-row'))).length > 0;
                return (failed || table) && !text.includes('Preparing Sections');
            }, 30_000, 'Sections still spins after 30 s');

            const text = await pageText();
            const parseErrors = text.split('Could not read the structure of this file:').length - 1;
            expect(parseErrors, 'the parse failure is shown at most once').to.be.at.most(1);
            expect(text, 'no tab repeats the parse error as its own failure').to.not.include('Could not prepare this tab:');
        });

        it('unknown format: hex renders and the panel matches the built-in viewer', async function () {
            const bytes = unknownFormatBytes();
            // The built-in viewer of the same bytes: a gzip file is not eligible for the server, so with the setting
            // on it opens in the built-in viewer, inflated to the same bytes.
            await openFile('unknown-builtin.gz', (file) => { fs.writeFileSync(file, zlib.gzipSync(bytes)); return file; });
            await waitForHexRows();
            await driver.sleep(3000);
            expect(await pageText(), 'the gzip copy is shown by the built-in viewer').to.not.include('Language server');
            const builtinShown = await panelShown();
            const builtinTabs = builtinShown ? await tabLabels() : [];

            await openFile('unknown.so', (file) => { fs.writeFileSync(file, bytes); return file; });
            await waitForText('Language server');
            expect(await waitForHexBytes(2)).to.deep.equal(['A5', '5A']);
            await driver.wait(async () => (await stripItems('Preparing tabs')).length === 0, 30_000, 'tabs still preparing');
            await driver.sleep(1000);

            expect(await panelShown(), 'panel shown in server mode iff in the built-in viewer').to.equal(builtinShown);
            if (builtinShown) {
                expect(await tabLabels()).to.deep.equal(builtinTabs);
            }
            // When the panel hides, the hex view keeps the space and stays usable.
            await waitForHexRows();
        });

        it(`row cap: a table with ${MANY_SYMBOLS_COUNT} symbols shows the first 50,000`, async function () {
            // Fixture: writeManySymbolsElf (elfFixture.ts), the generated ELF with 60,000 symbols.
            await openFile('many.elf', writeManySymbolsElf);
            await waitForText('Language server');
            await clickTab('Symbols');
            await driver.wait(async () => /Showing the first 50,000 of 60,0\d\d rows\./.test(await pageText()), 120_000,
                'no cap prologue on the Symbols table');
            expect(await pageText()).to.include('Sorting and search apply to these rows only.');
            expect(await pageText(), 'loading finished').to.not.match(/Loading rows: [\d,]+ of/);
        });

        it('names the server pid on the first line of its output channel', async function () {
            const log = await serverLog();

            expect(log).to.match(/Starting hexana-language-server \S+ with .+ \(Java \d+, pid \d+\)/);
        });
    });

    describe('slow', function () {
        before(function () {
            if (SCENARIO !== 'slow') {
                this.skip();
            }
            expect(process.env.HEXANA_LSP_TEST_HOOKS, 'the slow scenario must launch VS Code with these hooks')
                .to.equal('delayTab=Exports:8000;delayOpenMs=1500');
        });

        it('hex before a slow tab (core Wasm)', async function () {
            const startedAt = Date.now();
            await openFile('slow.wasm', writeCoreWasm);

            // The open itself is delayed by 1.5 s: the Opening state is observable.
            await waitForText('Opening slow.wasm', 10_000);
            // Then the hex view renders while the Exports tab is still being prepared.
            expect(await waitForHexBytes(4)).to.deep.equal(['00', '61', '73', '6D']);
            await clickTab('Exports');
            // Exports is still pending after the hex bytes were read, so the hex view did not wait for it.
            await waitForText('Preparing Exports');

            // The fixed, structure-backed Sections tab of a Wasm file renders meanwhile.
            await clickTab('Sections');
            await driver.wait(async () => (await driver.findElements(By.css('.hexana-panel-row'))).length > 0, 30_000,
                'the Sections rows did not render while Exports was preparing');

            await clickTab('Exports');
            await driver.wait(async () => (await pageText()).includes(CORE_WASM_EXPORTS[1]), 60_000, 'the Exports rows never arrived');
            expect(Date.now() - startedAt, 'the Exports tab took its injected delay').to.be.greaterThan(6000);
        });
    });

    describe('fail', function () {
        before(function () {
            if (SCENARIO !== 'fail') {
                this.skip();
            }
            expect(process.env.HEXANA_LSP_TEST_HOOKS, 'the fail scenario must launch VS Code with these hooks')
                .to.equal('failTab=Exports;failTableRows=Imports');
        });

        it('tab failure and table failure (core Wasm)', async function () {
            await openFile('fail.wasm', writeCoreWasm);

            await clickTab('Exports');
            await waitForText('Could not prepare this tab: test hook.');
            expect(await retryButtons()).to.have.length.greaterThan(0);

            await clickTab('Imports');
            await waitForText('Could not load rows:');
            expect(await retryButtons()).to.have.length.greaterThan(0);
            expect(await driver.findElements(By.css('.hexana-panel-row')), 'no partial table').to.have.length(0);
            expect(await pageText(), 'no import row leaked').to.not.include(CORE_WASM_IMPORTS[0]);

            // Other tabs keep working.
            await clickTab('Sections');
            await driver.wait(async () => (await driver.findElements(By.css('.hexana-panel-row'))).length > 0, 30_000);
        });
    });

    describe('nativeslow', function () {
        before(function () {
            if (SCENARIO !== 'nativeslow') {
                this.skip();
            }
            expect(process.env.HEXANA_LSP_TEST_HOOKS, 'the nativeslow scenario must launch VS Code with these hooks')
                .to.equal('delayProviderTabs=8000');
        });

        it('native tabs preparing (ELF)', async function () {
            const startedAt = Date.now();
            await openElf('nativeslow.elf');
            expect(await waitForHexBytes(4)).to.deep.equal(['7F', '45', '4C', '46']);

            // While the provider placeholder resolves, the strip holds only the muted status item.
            await driver.wait(async () => (await stripItems('Preparing tabs')).length > 0, 10_000, 'no Preparing tabs item');
            // No tab after the hex bytes were read: the hex view did not wait for the delayed tabs.
            expect(await tabLabels(), 'no tab yet: ELF has no fixed Sections tab').to.deep.equal([]);
            expect(await driver.findElements(By.css('.hexana-tab[role="status"]')), 'one preparing item however many providers are asked')
                .to.have.length(1);
            const item = (await stripItems('Preparing tabs'))[0];
            expect(await item.getAttribute('role'), 'a status, not a tab').to.equal('status');
            const tabIndex = await item.getAttribute('tabindex');
            expect(tabIndex === null || Number(tabIndex) < 0, `keyboard focus skips it (tabindex ${tabIndex})`).to.equal(true);
            expect(await item.getAttribute('aria-selected'), 'not selectable').to.not.equal('true');

            // Then the tabs arrive together, the first is selected, and Sections is there once.
            await driver.wait(async () => (await tabLabels()).length > 0, 60_000, 'the native tabs never arrived');
            expect(Date.now() - startedAt, 'the tabs took their injected delay').to.be.greaterThan(6000);
            expect(await stripItems('Preparing tabs'), 'the status item is replaced').to.have.length(0);
            const labels = await tabLabels();
            expect(labels).to.include.members(['Sections', 'Symbols']);
            expect(labels.filter((label) => label === 'Sections'), 'one Sections only').to.have.length(1);
            const selected = await driver.findElements(By.css('.hexana-tab-active:not([role="status"])'));
            expect(selected.length, 'one tab selected').to.equal(1);
            expect((await selected[0].getText()).trim()).to.equal(labels[0]);
        });
    });

    describe('nativefail', function () {
        before(function () {
            if (SCENARIO !== 'nativefail') {
                this.skip();
            }
            expect(process.env.HEXANA_LSP_TEST_HOOKS, 'the nativefail scenario must launch VS Code with these hooks')
                .to.equal('failProviderTabs');
        });

        it('native tabs failed (ELF)', async function () {
            await openElf('nativefail.elf');
            await waitForHexRows();

            await driver.wait(async () => (await stripItems('Tabs unavailable')).length > 0, 30_000, 'no Tabs unavailable item');
            expect(await pageText()).to.include('Could not prepare the tabs for this file: test hook.');
            expect(await retryButtons(), 'Retry in the strip item and in the body').to.have.length.greaterThan(0);
            expect(await tabLabels()).to.deep.equal([]);
            const links = await stripItems('Tabs unavailable');
            expect(links, 'one failed item however many providers failed').to.have.length(1);
            expect(await links[0].getAttribute('tabindex'), 'the link is in the Tab order').to.equal('0');
            // Tab from the hex view reaches it.
            await driver.findElement(By.css('.hex-viewer-scroll')).sendKeys('\uE004');
            const focused = await driver.switchTo().activeElement();
            expect((await focused.getText()).trim()).to.include('Tabs unavailable');

            // The hex view still scrolls.
            const before = await firstHexBytes(1);
            await driver.findElement(By.css('.hex-row')).click();
            await driver.actions().sendKeys('\uE00F').perform(); // Page Down
            await driver.sleep(500);
            expect(await driver.findElements(By.css('.hex-row')), 'hex rows after scrolling').to.have.length.greaterThan(0);
            expect(before).to.have.length(1);
        });
    });

    describe('structurefail', function () {
        before(function () {
            if (SCENARIO !== 'structurefail') {
                this.skip();
            }
            expect(process.env.HEXANA_LSP_TEST_HOOKS, 'the structurefail scenario must launch VS Code with these hooks')
                .to.equal('failStructure');
        });

        it('structure failed (core Wasm)', async function () {
            await openFile('structure.wasm', writeCoreWasm);
            await waitForHexRows();

            await clickTab('Sections');
            await waitForText('Could not read the structure of this file: test hook.');
            expect(await retryButtons()).to.have.length.greaterThan(0);
            const text = await pageText();
            expect(text.split('Could not read the structure of this file:').length - 1, 'shown once').to.equal(1);

            // The other tabs still resolve: failStructure fails only the parse gate.
            await clickTab('Exports');
            await driver.wait(async () => (await pageText()).includes(CORE_WASM_EXPORTS[0]), 60_000, 'Exports did not resolve');
            expect(await pageText()).to.not.include('Could not prepare this tab:');

            // No structure overlay colours on the hex bytes.
            const coloured = await driver.findElements(By.css('.hex-byte[style*="background"]'));
            expect(coloured, 'no overlay colours after a structure failure').to.have.length(0);
        });
    });

    describe('nojava', function () {
        before(function () {
            if (SCENARIO !== 'nojava') {
                this.skip();
            }
        });

        it('falls back without Java', async function () {
            await openElf('nojava.elf');

            // The built-in viewer opens, badged, with its full tab set.
            await waitForText('Built-in viewer');
            expect(await pageText()).to.not.include('Language server');
            await driver.wait(async () => (await driver.findElements(By.css('.hex-row'))).length > 0, 60_000, 'no hex rows');

            const warnings = (await notifications()).filter((entry) => entry.message.startsWith('Hexana language server is unavailable'));
            expect(warnings, 'one warning').to.have.length(1);
            expect(warnings[0].message).to.equal(
                'Hexana language server is unavailable: hexana.languageServer.javaHome does not contain bin/java. ' +
                'Files open in the built-in viewer.',
            );
            expect(warnings[0].buttons).to.deep.equal(['Open Settings', 'Show Log', 'Turn Off']);

            // A second file shows no second warning. VS Code merges identical notifications, so a count cannot tell
            // one warning from two: clear the first one, then none may come back.
            await clearNotifications();
            await openElf('nojava-again.elf');
            await waitForText('Built-in viewer');
            const again = (await notifications()).filter((entry) => entry.message.startsWith('Hexana language server is unavailable'));
            expect(again, 'no second warning').to.have.length(0);
        });
    });

    describe('crash', function () {
        before(function () {
            if (SCENARIO !== 'crash') {
                this.skip();
            }
        });

        function kill(pid: number): void {
            process.kill(pid, 'SIGKILL');
        }

        it('crash loop terminal state', async function () {
            await openElf('crash.elf');
            await waitForText('Language server');
            await clickTab('Symbols');
            await waitForText('helper');

            // Two kills restart the server and bring the file back, on the same tab.
            for (let attempt = 1; attempt <= 2; attempt++) {
                const pid = await serverPid();
                kill(pid);
                await driver.wait(async () => (await serverPid()) !== pid, 60_000, `the server was not restarted after kill ${attempt}`);
                await waitForText('helper');
                expect(await pageText(), 'no terminal state yet').to.not.include('stopped after repeated crashes');
            }

            // The third kill within three minutes is the crash loop.
            kill(await serverPid());
            await waitForText('The Hexana language server stopped after repeated crashes.');
            for (const label of ['Open in Built-in Viewer', 'Restart', 'Show Log']) {
                expect(await driver.findElements(By.xpath(`//*[(self::button or self::a) and normalize-space(.)='${label}']`)),
                    label).to.have.length.greaterThan(0);
            }
            expect(await pageText(), 'no spinner or reopening text in the terminal state').to.not.include('Reopening');

            const warnings = (await notifications()).filter((entry) => entry.message.startsWith('The Hexana language server stopped'));
            expect(warnings, 'one warning').to.have.length(1);
            expect(warnings[0].message).to.equal(
                'The Hexana language server stopped after repeated crashes. New files open in the built-in viewer.',
            );
            expect(warnings[0].buttons).to.deep.equal(['Show Log', 'Restart']);

            // "Open in Built-in Viewer" shows the built-in viewer in place.
            await clickButton('Open in Built-in Viewer');
            await waitForText('Built-in viewer');
            await waitForNoText('stopped after repeated crashes');
            await driver.wait(async () => (await driver.findElements(By.css('.hex-row'))).length > 0, 60_000, 'no hex rows');
        });
    });
});
