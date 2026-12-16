import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import { ChildProcess, spawn } from 'child_process';
import { DebugToolbar, InputBox, VSBrowser, WebDriver, Workbench } from 'vscode-extension-tester';
import { expect } from 'chai';
import { closeAllEditorsQuietly, dismissBlockingModal } from './test-utils';

/**
 * The basic attach flow with the most portable target: Node.js started
 * outside VS Code with `--inspect` on a fixed loopback port, running a
 * fixture module. It needs only Node.js, so it runs the same on macOS, Linux
 * and Windows.
 *
 * The workspace's `.vscode/launch.json` has an "Attach: pick a process"
 * configuration bound to `${command:hexana.pickWasmProcess}`; the test picks
 * the Node.js process in that QuickPick, waits for the debug session, stops
 * it with Disconnect, and checks the process kept running (detach, not kill).
 */
describe('Hexana Wasm attach – Node.js inspector', function () {
    this.timeout(180_000);

    const dir = process.cwd();
    const fixturesDir = dir.indexOf('ui-test') >= 0
        ? path.resolve(dir, '..', '..', 'fixtures')
        : path.resolve(dir, 'fixtures');
    const WASM = path.resolve(fixturesDir, 'debug-add.wasm');
    const CONFIGURATION = 'Attach: pick a process';

    let driver: WebDriver;
    let node: ChildProcess | undefined;
    let runnerDir: string | undefined;

    before(async function () {
        const browser = VSBrowser.instance;
        if (!browser) {
            this.skip();
            return;
        }
        driver = browser.driver;
        expect(fs.existsSync(WASM), `Missing fixture: ${WASM}`).to.equal(true);
        ({ node, runnerDir } = await startNodeWithInspector(WASM));
        // Let the workbench and the extension finish activating.
        await driver.sleep(5000);
    });

    after(async function () {
        this.timeout(30_000);
        try {
            const toolbar = await DebugToolbar.create(2_000);
            await toolbar.disconnect();
        } catch {
            // no session left
        }
        node?.kill();
        if (runnerDir) fs.rmSync(runnerDir, { recursive: true, force: true });
        await closeAllEditorsQuietly(driver);
    });

    it('attaches through the process picker and detaches on stop', async function () {
        const pid = node!.pid!;
        await dismissBlockingModal(driver);

        // "Debug: Select and Start Debugging" instead of the Run and Debug view's dropdown: the dropdown's
        // markup changes between VS Code versions, and ExTester only drives the current one (on 1.102 the
        // option rows are never found). The command's quick pick is the same on every supported version.
        // launch.json may still be loading, so retry until the configuration is offered.
        await driver.wait(async () => {
            const configs = await openQuickPick('Debug: Select and Start Debugging');
            const config = await findPick(configs, label => label === CONFIGURATION);
            if (config) {
                await config.select();
                return true;
            }
            await configs.cancel();
            return false;
        }, 60_000, `Launch configuration '${CONFIGURATION}' was not offered`);

        // The picker lists only processes with a debug endpoint, labelled `<executable> (<pid>)`.
        // Wait for it by its content: the configuration quick pick above may still be closing.
        const item = await driver.wait(async () => {
            try {
                const input = await InputBox.create(5_000);
                if ((await input.getText()) !== String(pid)) await input.setText(String(pid));
                return await findPick(input, label => label.includes(`(${pid})`));
            } catch {
                return undefined;
            }
        }, 30_000, `The process picker did not offer Node.js ${pid}`);
        await item!.select();

        // An attach session offers Disconnect, not Stop.
        const toolbar = await DebugToolbar.create(60_000);
        await toolbar.disconnect();
        await driver.wait(async () => {
            try {
                await DebugToolbar.create(500);
                return false;
            } catch {
                return true;
            }
        }, 30_000, 'The debug session did not end after Disconnect');

        // Detaching is asynchronous; give a kill time to show.
        await driver.sleep(3_000);
        expect(node!.exitCode, `Node.js ${pid} exited after the session stopped`).to.equal(null);
        expect(node!.signalCode).to.equal(null);
    });
});

/** Runs [command] from the command palette and returns the quick pick it opens. */
async function openQuickPick(command: string): Promise<InputBox> {
    await new Workbench().executeCommand(command);
    return InputBox.create(10_000);
}

/** The first quick pick item of [input] whose label matches; stale rows of a re-rendering list are skipped. */
async function findPick(input: InputBox, matches: (label: string) => boolean) {
    for (const pick of await input.getQuickPicks()) {
        try {
            if (matches(await pick.getLabel())) return pick;
        } catch {
            // The row was re-rendered.
        }
    }
    return undefined;
}

/** Starts `node --inspect=127.0.0.1:<free port>` running [wasm] once per second; resolves once it prints "ready". */
async function startNodeWithInspector(wasm: string): Promise<{ node: ChildProcess; runnerDir: string }> {
    const runnerDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-attach-node-'));
    const runner = path.join(runnerDir, 'runner.mjs');
    // The module path is passed as an argument, so no quoting rules apply.
    fs.writeFileSync(runner, [
        'import { readFileSync } from "node:fs";',
        'const { instance } = await WebAssembly.instantiate(readFileSync(process.argv[2]));',
        'const add = instance.exports.add;',
        'let i = 0;',
        'setInterval(() => { console.log(`tick ${i}: ${add ? add(i, 1) : i}`); i++; }, 1000);',
        'console.log("ready");',
    ].join('\n'));
    const port = await freeLoopbackPort();
    const node = spawn(process.execPath, [`--inspect=127.0.0.1:${port}`, runner, wasm], {
        stdio: ['ignore', 'pipe', 'pipe'],
        windowsHide: true,
    });
    let output = '';
    await new Promise<void>((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error(`Node.js printed no 'ready' in 30 s: ${output}`)), 30_000);
        const onData = (chunk: Buffer) => {
            output += chunk.toString();
            if (output.includes('ready')) {
                clearTimeout(timer);
                resolve();
            }
        };
        node.stdout!.on('data', onData);
        node.stderr!.on('data', onData);
        node.once('exit', (code) => {
            clearTimeout(timer);
            reject(new Error(`Node.js exited with ${code}: ${output}`));
        });
    });
    console.log(`External Node.js pid ${node.pid}, inspector 127.0.0.1:${port}, module ${wasm}`);
    return { node, runnerDir };
}

function freeLoopbackPort(): Promise<number> {
    return new Promise((resolve, reject) => {
        const server = net.createServer();
        server.once('error', reject);
        server.listen(0, '127.0.0.1', () => {
            const { port } = server.address() as net.AddressInfo;
            server.close(() => resolve(port));
        });
    });
}
