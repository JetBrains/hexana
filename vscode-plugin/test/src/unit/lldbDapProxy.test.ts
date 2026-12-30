import {ChildProcess, spawn} from 'child_process';
import * as path from 'path';
import {expect} from 'chai';
import {DapClient, DebugHarness, isAlive, isExtensionLibBuilt, letEventsPass, waitFor} from './debug-harness';

/** Who ends the runtime, and who answers VS Code, when `lldb-dap` does not work. */
describe('lldb-dap proxy', function () {
    this.timeout(30000);

    let harness: DebugHarness;
    let clients: DapClient[];

    before(function () {
        // `lldb-dap` and the runtime are shell scripts here.
        if (process.platform === 'win32' || !isExtensionLibBuilt()) this.skip();
    });

    beforeEach(function () {
        harness = new DebugHarness();
        clients = [];
    });

    afterEach(function () {
        clients.forEach((client) => client.adapter.dispose());
        harness.dispose();
    });

    async function startRuntime(): Promise<ChildProcess> {
        const script = harness.script('runtime', 'exec sleep 600');
        const runtime = spawn(script, [], {stdio: ['pipe', 'pipe', 'pipe']});
        await waitFor('the runtime runs', () => harness.pids(script).length > 0);
        return runtime;
    }

    /** A proxy as `WasmDebugAdapter` creates it. An attached session does not own the runtime. */
    function start(lldbDap: string, runtime: ChildProcess, isAttached = false): DapClient {
        const {LldbDapProxy} = harness.load('LldbDapDebugAdapter');
        const proxy = new LldbDapProxy(lldbDap, [], false);
        if (isAttached) proxy.setAttachEndpoint('127.0.0.1', 1);
        else proxy.setIwasmProcess(runtime);
        proxy.start();
        const client = new DapClient(proxy);
        clients.push(client);
        return client;
    }

    /** An `lldb-dap` that waits for a request, answers request 1 as a `launch`, and then does [rest]. */
    function answering(success: boolean, rest: string): string {
        const message = success ? undefined : 'no process';
        const json = JSON.stringify({seq: 1, type: 'response', request_seq: 1, command: 'launch', success, message});
        return harness.script('lldb-dap', 'head -c 1 > /dev/null', `printf 'Content-Length: ${json.length}\\r\\n\\r\\n%s' '${json}'`, rest);
    }

    const missing = (): string => path.join(harness.folder, 'no-lldb-dap');
    const exiting = (): string => harness.script('lldb-dap', 'head -c 1 > /dev/null', 'exit 3');

    const ended = (runtime: ChildProcess): Promise<void> => waitFor('the runtime is ended', () => !isAlive(runtime.pid!));

    async function expectOneFailure(client: DapClient, seq: number, command: string): Promise<void> {
        expect(await client.response(seq)).to.include({command, success: false});
        await letEventsPass();
        expect(client.responses(seq)).to.have.length(1);
    }

    it('fails the launch and ends the runtime when lldb-dap does not exist', async function () {
        const runtime = await startRuntime();
        const client = start(missing(), runtime);
        const seq = client.send('launch');

        await expectOneFailure(client, seq, 'launch');
        await ended(runtime);
    });

    it('answers a request that comes after lldb-dap failed to start', async function () {
        const runtime = await startRuntime();
        const client = start(missing(), runtime);
        await letEventsPass();

        await expectOneFailure(client, client.send('initialize'), 'initialize');
        await ended(runtime);
    });

    it('fails the launch and ends the runtime when lldb-dap exits early', async function () {
        const runtime = await startRuntime();
        const client = start(exiting(), runtime);

        await expectOneFailure(client, client.send('launch'), 'launch');
        await ended(runtime);
    });

    it('ends the runtime when lldb-dap cannot launch, and passes its answer on once', async function () {
        const runtime = await startRuntime();
        const client = start(answering(false, 'exec sleep 600'), runtime);
        const seq = client.send('launch');

        await expectOneFailure(client, seq, 'launch');
        expect(client.responses(seq)[0].message).to.equal('no process');
        await ended(runtime);
    });

    it('does not answer again when lldb-dap exits after its failure', async function () {
        const runtime = await startRuntime();
        const client = start(answering(false, 'exit 1'), runtime);

        await expectOneFailure(client, client.send('launch'), 'launch');
        await ended(runtime);
    });

    it('leaves the runtime alone after a successful launch, until lldb-dap exits', async function () {
        const runtime = await startRuntime();
        const client = start(answering(true, 'exec sleep 600'), runtime);

        expect((await client.request('launch')).success).to.equal(true);
        await letEventsPass();
        expect(isAlive(runtime.pid!)).to.equal(true);

        process.kill(harness.pids(path.join(harness.folder, 'lldb-dap'))[0]);
        await ended(runtime);
    });

    describe('attached session', function () {
        for (const [name, lldbDap] of [
            ['does not exist', missing],
            ['exits early', exiting],
            ['cannot attach', () => answering(false, 'exec sleep 600')],
        ] as Array<[string, () => string]>) {
            it(`fails the attach and does not touch the target when lldb-dap ${name}`, async function () {
                const target = await startRuntime();
                const client = start(lldbDap(), target, true);

                await expectOneFailure(client, client.send('attach'), 'attach');
                expect(isAlive(target.pid!)).to.equal(true);
            });
        }
    });
});
