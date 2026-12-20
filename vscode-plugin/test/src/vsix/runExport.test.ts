import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import {expect} from 'chai';
import {installVscodeMock, VscodeMock} from '../unit/vscode-mock';

/** The installed extension, see `wasmAttach.test.ts`. */
const EXTENSION_DIR = process.env.HEXANA_INSTALLED_EXTENSION_DIR ?? '';
const OUT = path.join(EXTENSION_DIR, 'out');
const EXTENSION_LIB_BUNDLE = path.join('extension-lib', 'build', 'kotlin-webpack', 'js', 'productionExecutable', 'extension-lib.js');

/** The test root is `vscode-plugin/test`; compiled tests are in `out/vsix`. */
const FIXTURES = path.resolve(__dirname, '..', '..', 'fixtures', 'run');

/** Exports `d` (readable) and `e` (cannot be read): `E` of `PartialComponentSamples`. */
const BROKEN_EXPORTS = Buffer.from('0061736d0d0001000b0f02000164050000000165050001' + '0240', 'hex');

const IMPORT = 'x:y/f';
const skippedFilesWarning = (name: string) =>
    `No component was found that exports '${name}'. Skipped because it could not be read completely: broken.wasm. ` +
    'Starting without this import.';
const SKIPPED_FILES_WARNING = skippedFilesWarning(IMPORT);

/** `LINK_REGEX` of VS Code, `src/vs/base/common/linkedText.ts`: what it turns into a link in a notification. */
const VSCODE_LINK = /\[([^\]]+)\]\(((?:https?:\/\/|command:|file:)[^\)\s]+)(?: (["'])(.+?)(\3))?\)/gi;

/** Text with every kind of link that VS Code knows, and the same text as a message must show it. */
const LINKS = '[a](command:x.y) [[b](COMMAND:x?%5B1%5D "t") [c\n(d)](Https://e.example) [f](http://g \'h\') [i](file:///j)';
const SHOWN_LINKS =
    '[a] (command:x.y) [[b] (COMMAND:x?%5B1%5D "t") [c\n(d)] (Https://e.example) [f] (http://g \'h\') [i] (file:///j)';

// The mutable module object. Production code reads `execFileSync` from it at every call.
const childProcess = require('child_process') as {execFileSync: unknown};

/**
 * Run and Debug of a component from a folder with other `.wasm` files. The extension library is real, `vscode` is
 * mocked. `child_process.execFileSync` is replaced, so the result does not depend on the installed tools: only
 * `wasm-tools` exists, and its `compose` answers what a test sets.
 */
describe('run export next to an unreadable file (installed extension)', function () {
    const originalExecFileSync = childProcess.execFileSync;
    const originalHome = {HOME: process.env.HOME, USERPROFILE: process.env.USERPROFILE};
    const originalConsole = {log: console.log, warn: console.warn, error: console.error};

    let vscode: VscodeMock;
    let folder: string;
    let consumer: string;
    let composeCalls: string[][];
    /** The error output of `wasm-tools compose`, or null when it succeeds. */
    let composeFailure: string | null;

    before(function () {
        if (!EXTENSION_DIR || !fs.existsSync(path.join(EXTENSION_DIR, EXTENSION_LIB_BUNDLE))) {
            throw new Error(
                `HEXANA_INSTALLED_EXTENSION_DIR must name an installed Hexana extension with ${EXTENSION_LIB_BUNDLE}; ` +
                `got '${EXTENSION_DIR}'. run-tests.ts sets it after install-vsix.`,
            );
        }
    });

    beforeEach(function () {
        folder = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-run-test-'));
        fs.writeFileSync(path.join(folder, 'package.json'), '{}'); // makes the folder the root of the search
        consumer = copyFixture('consumer.wasm', 'c.wasm');

        // The tool search looks into ~/.cargo/bin before PATH.
        process.env.HOME = folder;
        process.env.USERPROFILE = folder;
        composeCalls = [];
        composeFailure = null;
        childProcess.execFileSync = fakeExecFileSync;

        vscode = installVscodeMock();
        clearOutModuleCache();
    });

    afterEach(function () {
        Object.assign(console, originalConsole);
        vscode.restore();
        clearOutModuleCache();
        childProcess.execFileSync = originalExecFileSync;
        restoreEnvironment('HOME', originalHome.HOME);
        restoreEnvironment('USERPROFILE', originalHome.USERPROFILE);
        fs.rmSync(folder, {recursive: true, force: true});
    });

    it('uses the provider and says nothing about the broken file', async function () {
        writeBroken();
        const provider = copyFixture('provider.wasm', 'provider.wasm');

        await run('run');

        expect(composeCalls).to.have.length(1);
        expect(composeCalls[0]).to.include.members([consumer, provider]);
        expectNoMessage();
        expect(startedText()).to.contain('composed_pass1.wasm');
    });

    it('starts without the import and names the broken file once', async function () {
        writeBroken();

        await run('run');

        expect(warningTexts()).to.deep.equal([SKIPPED_FILES_WARNING]);
        expect(vscode.errors).to.deep.equal([]);
        expect(composeCalls).to.deep.equal([]);
        expect(startedText()).to.contain('c.wasm');
    });

    it('debugs without the import and names the broken file once', async function () {
        writeBroken();

        await run('debug');

        expect(warningTexts()).to.deep.equal([SKIPPED_FILES_WARNING]);
        expect(vscode.errors).to.deep.equal([]);
        expect(vscode.terminals).to.deep.equal([]);
        expect(vscode.debugConfigurations).to.have.length(1);
        expect(vscode.debugConfigurations[0]).to.include({type: 'wasm', runtime: 'wasmtime', wasmFile: consumer});
    });

    it('says nothing when an import is open and no file was skipped', async function () {
        await run('run');

        expectNoMessage();
        expect(startedText()).to.contain('c.wasm');
    });

    it('gives the reason of the tool when composition fails', async function () {
        copyFixture('mismatch.wasm', 'mismatch.wasm');
        composeFailure = [
            'WARNING: `wasm-tools compose` has been deprecated.',
            '',
            'Please use `wac` instead. You can find more information about `wac` at https://github.com/bytecodealliance/wac.',
            'error: failed to connect instance `root` to definition component `mismatch.wasm`',
            '',
            'Caused by:',
            '    0: source instance export `x:y/f` is not compatible with target instance import `x:y/f`',
        ].join('\n');

        await run('run');

        expect(warningTexts()).to.deep.equal([
            'Could not compose the component with wasm-tools: ' +
            'failed to connect instance `root` to definition component `mismatch.wasm`. Running the original file.',
        ]);
        expect(vscode.errors).to.deep.equal([]);
        expect(startedText()).to.contain('c.wasm').and.not.contain('composed_pass');
    });

    describe('text that looks like a link', function () {
        it('is one before it is shown', function () {
            expect(LINKS.replace(/\n/g, ' ').match(VSCODE_LINK)).to.have.length(5);
        });

        it('in an import name does not become a link', async function () {
            writeBroken();

            await run('run', LINKS);

            expectShownWithoutLinks(warningTexts(), skippedFilesWarning(SHOWN_LINKS));
        });

        it('in the output of the tool does not become a link', async function () {
            copyFixture('mismatch.wasm', 'mismatch.wasm');
            composeFailure = 'error: [a](command:x.y) and [b](https://e.example)';

            await run('run');

            expectShownWithoutLinks(
                warningTexts(),
                'Could not compose the component with wasm-tools: [a] (command:x.y) and [b] (https://e.example). ' +
                'Running the original file.',
            );
        });

        it('in the reason of a failed start does not become a link', async function () {
            const mock = vscode.module as {window: Record<string, unknown>};
            mock.window.createTerminal = () => { throw new Error(LINKS); };

            await run('run');

            expectShownWithoutLinks(vscode.errors, `Cannot run: ${SHOWN_LINKS}`);
        });

        function expectShownWithoutLinks(shown: string[], expected: string): void {
            expect(shown).to.deep.equal([expected]);
            // VS Code replaces line breaks before it looks for links.
            expect(shown[0].replace(/\r\n|\n|\r/g, ' ').match(VSCODE_LINK)).to.equal(null);
        }
    });

    describe('a start that fails', function () {
        const cases: Array<{name: string; thrown: unknown; message: RegExp}> = [
            {name: 'error with a text', thrown: new Error('no terminal profile'), message: /^Cannot run: no terminal profile\.?$/},
            {name: 'error without a text', thrown: new Error(), message: /^Cannot run: unknown error\.?$/},
            {name: 'thrown undefined', thrown: undefined, message: /^Cannot run: unknown error\.?$/},
            {name: 'thrown object without a message', thrown: {}, message: /^Cannot run: unknown error\.?$/},
        ];
        for (const {name, thrown, message} of cases) {
            it(`shows one message: ${name}`, async function () {
                const mock = vscode.module as {window: Record<string, unknown>};
                mock.window.createTerminal = () => { throw thrown; };

                let rejected = false;
                await run('run').catch(() => { rejected = true; });

                expect(rejected, 'the promise must not reject, its caller ignores it').to.equal(false);
                expect(vscode.errors).to.have.length(1);
                expect(vscode.errors[0]).to.match(message);
                expect(vscode.warnings).to.deep.equal([]);
            });
        }
    });

    /** The message that the Run dialog of the editor sends. */
    async function run(action: 'run' | 'debug', componentImport = IMPORT): Promise<void> {
        const {runExport} = require(path.join(OUT, 'WasmRunConfigurations'));
        console.log = console.warn = console.error = () => undefined; // failures are logged on purpose
        try {
            await runExport({uri: {fsPath: consumer}}, {
                exportName: 'wasi:cli/run@0.2.0',
                invokeArgs: '',
                programArgs: '',
                isComponent: true,
                componentImports: [componentImport],
                runtime: 'wasmtime',
                action,
            });
        } finally {
            Object.assign(console, originalConsole);
        }
    }

    function warningTexts(): string[] {
        return vscode.warnings.map((warning) => warning.message);
    }

    function startedText(): string {
        expect(vscode.terminals).to.have.length(1);
        expect(vscode.terminals[0].sent).to.have.length(1);
        return vscode.terminals[0].sent[0];
    }

    function expectNoMessage(): void {
        expect({messages: vscode.messages, warnings: vscode.warnings, errors: vscode.errors})
            .to.deep.equal({messages: [], warnings: [], errors: []});
    }

    function writeBroken(): void {
        fs.writeFileSync(path.join(folder, 'broken.wasm'), BROKEN_EXPORTS);
    }

    function copyFixture(fixture: string, name: string): string {
        const target = path.join(folder, name);
        fs.copyFileSync(path.join(FIXTURES, fixture), target);
        return target;
    }

    function fakeExecFileSync(command: string, args: string[]): Buffer {
        const program = path.basename(command, '.exe');
        const isToolSearch = program === 'which' || program === 'where';
        if (isToolSearch && path.basename(args[0], '.exe') === 'wasm-tools') return Buffer.from('');
        if (program === 'wasm-tools' && args[0] === 'compose') {
            composeCalls.push(args);
            if (composeFailure !== null) {
                throw Object.assign(new Error('Command failed'), {stderr: Buffer.from(composeFailure)});
            }
            fs.copyFileSync(args[1], args[args.indexOf('-o') + 1]);
            return Buffer.from('');
        }
        throw new Error(`Not installed in this test: ${command} ${args.join(' ')}`);
    }
});

function restoreEnvironment(name: string, value: string | undefined): void {
    if (value === undefined) delete process.env[name];
    else process.env[name] = value;
}

function clearOutModuleCache(): void {
    const outputDir = path.resolve(OUT) + path.sep;
    for (const key of Object.keys(require.cache)) {
        if (key.startsWith(outputDir)) delete require.cache[key];
    }
}
