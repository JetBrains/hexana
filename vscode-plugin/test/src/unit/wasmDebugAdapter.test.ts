import {expect} from 'chai';
import {DebugHarness, fixture, isAlive, isExtensionLibBuilt, letEventsPass, waitFor} from './debug-harness';

/** A runtime that was started for a session must not outlive a session that could not be created. */
describe('Wasm debug adapter factory', function () {
    this.timeout(30000);

    let harness: DebugHarness;

    before(function () {
        // The runtimes are shell scripts here.
        if (process.platform === 'win32' || !isExtensionLibBuilt()) this.skip();
    });

    beforeEach(function () {
        harness = new DebugHarness();
    });

    afterEach(function () {
        harness.dispose();
    });

    for (const {runtime, setting, ready} of [
        {runtime: 'wasmtime', setting: 'hexana.wasmtimePath', ready: 'Debugger listening on 127.0.0.1:1'},
        {runtime: 'wamr', setting: 'hexana.wamrPath', ready: 'Debug server listening on 127.0.0.1:1'},
    ]) {
        describe(runtime, function () {
            let script: string;

            beforeEach(function () {
                script = harness.script(runtime, `echo '${ready}'`, 'exec sleep 600');
                harness.vscode.settings[setting] = script;
                harness.vscode.settings['hexana.lldbDapPath'] = harness.script('lldb-dap', 'exec sleep 600');
            });

            async function createAdapter(): Promise<any> {
                harness.load('WasmDebugAdapter').registerWasmDebugAdapter(harness.context);
                const configuration = {type: 'wasm', request: 'launch', runtime, wasmFile: fixture('c-dwarf4-O0')};
                return harness.adapterFactories[0].createDebugAdapterDescriptor({id: '1', type: 'wasm', configuration}, undefined);
            }

            async function expectErrorAndNoRuntime(): Promise<void> {
                const rejection = await createAdapter().then(() => '', (error: unknown) => String(error));

                expect([rejection, ...harness.vscode.errors].join('\n')).to.contain('the proxy is broken');
                const pids = harness.pids(script);
                expect(pids).to.have.length(1);
                await waitFor('the runtime is ended', () => !isAlive(pids[0]));
            }

            it('is ended when the proxy cannot be created', async function () {
                harness.load('LldbDapDebugAdapter').LldbDapProxy = class {
                    constructor() { throw new Error('the proxy is broken'); }
                };
                await expectErrorAndNoRuntime();
            });

            it('is ended when the proxy cannot be started', async function () {
                harness.load('LldbDapDebugAdapter').LldbDapProxy.prototype.start = () => { throw new Error('the proxy is broken'); };
                await expectErrorAndNoRuntime();
            });

            it('runs on when the proxy is started', async function () {
                const {implementation} = await createAdapter();
                try {
                    await letEventsPass();
                    expect(harness.vscode.errors).to.deep.equal([]);
                    expect(harness.pids(script).map(isAlive)).to.deep.equal([true]);
                } finally {
                    implementation.dispose();
                }
            });
        });
    }
});
