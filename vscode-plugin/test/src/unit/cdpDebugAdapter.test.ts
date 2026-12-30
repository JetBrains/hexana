import * as fs from 'fs';
import * as path from 'path';
import {expect} from 'chai';
import {
    CHANNEL, codeStart, DapClient, DebugHarness, extensionLib, FakeCdpTarget, fixture, freePort, intAt, isAlive, isExtensionLibBuilt,
    letEventsPass, localValue, rawLocals, waitFor,
} from './debug-harness';

/** Node.js and browser sessions whose module has DWARF 5, or debug info that cannot be read completely. */
describe('CDP debug adapter', function () {
    this.timeout(30000);

    let harness: DebugHarness;
    let clients: DapClient[];

    before(function () {
        if (!isExtensionLibBuilt()) this.skip();
    });

    beforeEach(function () {
        harness = new DebugHarness();
        clients = [];
    });

    afterEach(function () {
        clients.forEach((client) => client.adapter.dispose());
        harness.dispose();
    });

    type Runtime = 'nodejs' | 'browser';

    function client(configuration: Record<string, unknown>, runtime: Runtime = 'nodejs'): DapClient {
        const {CdpDebugAdapter} = harness.load('CdpDebugAdapter');
        const result = new DapClient(new CdpDebugAdapter(runtime, configuration), harness.events);
        clients.push(result);
        return result;
    }

    /** A session attached to a target that runs [module]. With [isLocal] the configuration names the file of the module. */
    async function attached(
        module: string, isLocal = true, target = new FakeCdpTarget(fixture(module)), runtime: Runtime = 'nodejs',
    ) {
        harness.connectTo(target);
        const session = client({request: 'attach', wsUrl: 'ws://fake', ...(isLocal ? {wasmFile: fixture(module)} : {})}, runtime);
        expect((await session.request('attach')).success).to.equal(true);
        return {session, target};
    }

    /** Loads the page again. The adapter asks for the bytes of the module a second time. Only a browser session does this. */
    async function reloadPage(session: DapClient, target: FakeCdpTarget): Promise<void> {
        expect(target.count('Debugger.getScriptSource')).to.equal(1);
        target.navigate();
        // Without this the request would be handled before the adapter knows about the reload.
        await letEventsPass();
        await session.request('setBreakpoints', {source: {path: '/src/wasm_debug.c'}, breakpoints: [{line: 21}]});
        await letEventsPass();
        expect(target.count('Debugger.getScriptSource')).to.equal(2);
    }

    async function variables(module: string, functionName: string, offset: number): Promise<string[]> {
        const {session, target} = await attached(module);
        return session.variablesAt(target, functionName, offset);
    }

    /** The variables lie one after the other, the first one at the address in local 4 plus [first]. */
    const inMemory = (first: number, ...names: string[]): string[] =>
        names.map((name, index) => `${name} = ${intAt(localValue(4) + first - 4 * index)}`);

    describe('message about incomplete debug info', function () {
        const variablesLost = 'Not fully read: variables and types, inlined calls. Breakpoints and stepping are not affected.';
        const linesLost = 'Not fully read: source positions. Line breakpoints and steps may not work.';

        it('is shown after the response, with the name of the module', async function () {
            await attached('broken/unsupported-form');
            await waitFor('a message', () => harness.warnings.length > 0);
            await letEventsPass();

            expect(harness.warnings).to.deep.equal([
                {message: `Debug info of unsupported-form.wasm is incomplete. ${variablesLost}`, buttons: ['Show Output']},
            ]);
            expect(harness.events.indexOf('warning')).to.be.greaterThan(harness.events.indexOf('response attach true'));
            expectCauseInLog('broken/unsupported-form', 'unsupported-form.wasm');
            expect(harness.openedChannels).to.deep.equal([]);
        });

        it('is shown once although the module is loaded twice', async function () {
            const module = 'broken/unsupported-form';
            const {session, target} = await attached(module, false, new FakeCdpTarget(fixture(module)), 'browser');
            await waitFor('a message', () => harness.warnings.length > 0);

            await reloadPage(session, target);

            expect(harness.warnings.map((warning) => warning.message))
                .to.deep.equal([`Debug info of the attached module is incomplete. ${variablesLost}`]);
        });

        it('names source positions when no line table was read', async function () {
            await attached('broken/line-table');
            await waitFor('a message', () => harness.warnings.length > 0);

            expect(harness.warnings.map((warning) => warning.message))
                .to.deep.equal([`Debug info of line-table.wasm is incomplete. ${linesLost}`]);
            expectCauseInLog('broken/line-table', 'line-table.wasm');
        });

        for (const moduleBytes of ['left out', 'refused'] as const) {
            it(`names all parts once when the bytes of the attached module are ${moduleBytes}`, async function () {
                const target = new FakeCdpTarget(fixture('c-dwarf5-O0'));
                target.moduleBytes = moduleBytes;
                const {session} = await attached('c-dwarf5-O0', false, target, 'browser');
                await waitFor('a message', () => harness.warnings.length > 0);

                await reloadPage(session, target);

                expect(harness.warnings).to.deep.equal([{
                    message: 'Debug info of the attached module is incomplete. ' +
                        'Not fully read: source positions, variables and types, inlined calls. Line breakpoints and steps may not work.',
                    buttons: ['Show Output'],
                }]);
            });
        }

        it('opens the existing output channel', async function () {
            harness.clicksButton = true;
            await attached('broken/unsupported-form');

            await waitFor('the channel is opened', () => harness.openedChannels.length > 0);
            expect(harness.openedChannels).to.deep.equal([CHANNEL]);
            expect(harness.channels).to.deep.equal([CHANNEL]);
        });

        for (const module of ['c-dwarf5-O0', 'c-dwarf5-O2', 'c-dwarf4-O0']) {
            it(`is not shown for the intact ${module}`, async function () {
                const {session, target} = await attached(module);
                // The debug info was read, and not only silently dropped.
                expect((await session.framesAt(target, 'mix', 0x54))[0].source.name).to.equal('wasm_debug.c');
                await letEventsPass();
                expect(harness.warnings).to.deep.equal([]);
            });
        }

        function expectCauseInLog(module: string, fileName: string): void {
            const {logLine} = extensionLib().SourceLocationResolver.load(new Int8Array(fs.readFileSync(fixture(module))), fileName, false);
            expect(harness.log.filter((line) => line.includes(logLine))).to.have.length(1);
        }
    });

    describe('failed launch', function () {
        before(function () {
            if (process.platform === 'win32') this.skip();
        });

        it('ends Node.js when nobody listens on its debug URL, and does not mention the debug info', async function () {
            const port = await freePort();
            const node = harness.script('node', `echo 'Debugger listening on ws://127.0.0.1:${port}/session' >&2`, 'exec sleep 600');
            const session = client({request: 'launch', nodePath: node, wasmFile: fixture('broken/unsupported-form'), cwd: harness.folder});

            const response = await session.request('launch', {}, 15000);

            expect(response.success).to.equal(false);
            expect(response.message).to.contain('CDP connection failed');
            const [pid] = harness.pids(node);
            await waitFor('Node.js is ended', () => !isAlive(pid));
            await letEventsPass();
            expect(harness.warnings).to.deep.equal([]);
        });

        it('leaves Node.js alone when the debugger connects', async function () {
            const node = harness.script('node', "echo 'Debugger listening on ws://127.0.0.1:1/session' >&2", 'exec sleep 600');
            harness.connectTo(new FakeCdpTarget(fixture('c-dwarf4-O0'), false));
            const session = client({request: 'launch', nodePath: node, wasmFile: fixture('c-dwarf4-O0'), cwd: harness.folder});

            expect((await session.request('launch', {}, 15000)).success).to.equal(true);
            await letEventsPass();
            expect(isAlive(harness.pids(node)[0])).to.equal(true);
        });
    });

    describe('variables', function () {
        it('lists the raw locals of a function of an unread unit', async function () {
            // Not "left", "right" and "sum" of `add`, whose name begins like this one.
            expect(await variables('broken/one-unit-unsupported', 'add_twice', 0x3ba)).to.deep.equal(rawLocals());
        });

        it('hides a function that complete debug info does not know, as before', async function () {
            expect(await variables('c-dwarf4-O0', 'helper', 0x24f0)).to.deep.equal([]);
        });

        it('lists raw locals next to a named one when some locations were not read', async function () {
            expect(await variables('c-dwarf5-O2', 'mix', 0x54)).to.deep.equal([`seed = ${localValue(0)}`, ...rawLocals(1)]);
        });

        it('lists only the variables of a function that was read completely', async function () {
            // Nothing of the function that the linker removed, whose range covers these addresses too.
            expect(await variables('c-dwarf4-O0', 'mix', 0xc8)).to.deep.equal(inMemory(12, 'seed', 'count', 'total', 'step'));
            expect(await variables('c-dwarf4-O0', 'add', 0x42)).to.deep.equal(inMemory(12, 'left', 'right', 'sum'));
        });

        for (const module of ['c-dwarf5-O0', 'broken/line-table']) {
            it(`are complete in ${module}`, async function () {
                expect(await variables(module, 'add', 0x42)).to.deep.equal(inMemory(12, 'left', 'right', 'sum'));
                expect(await variables(module, 'mix', 0xc8)).to.deep.equal(inMemory(12, 'seed', 'count', 'total', 'step'));
            });
        }

        for (const module of ['c-dwarf5-two-units', 'broken/one-line-table']) {
            it(`are complete in ${module}`, async function () {
                expect(await variables(module, 'add_twice', 0x3ba)).to.deep.equal(inMemory(20, 'first', 'bonus', 'twice'));
                expect(await variables(module, 'add_thrice', 0x468)).to.deep.equal(inMemory(20, 'second', 'extra', 'thrice'));
                expect(await variables(module, 'add', 0x42)).to.deep.equal(inMemory(12, 'left', 'right', 'sum'));
            });
        }
    });

    describe('stack frames in an inlined call', function () {
        for (const {intact, broken, name, inlined, offset, file, lines} of [
            {
                intact: 'c-dwarf5-O0', broken: 'broken/line-table',
                name: 'classify', inlined: 'scale (inlined)', offset: 0x190, file: 'wasm_debug.c', lines: [9, 35],
            },
            {
                intact: 'c-dwarf5-two-units', broken: 'broken/one-line-table',
                name: 'add_twice', inlined: 'widen (inlined)', offset: 0x396, file: 'wasm_second.c', lines: [6, 10],
            },
        ]) {
            it(`have source lines in ${intact}`, async function () {
                const {session, target} = await attached(intact);
                const frames = await session.framesAt(target, name, offset);
                expect(frames.map((frame) => [frame.name, frame.source?.name, frame.line]))
                    .to.deep.equal([[inlined, file, lines[0]], [name, file, lines[1]]]);
            });

            it(`show the module in ${broken}, and the same variables`, async function () {
                const module = fixture(broken);
                const column = codeStart(module) + offset + 1;
                const {session, target} = await attached(broken);
                const frames = await session.framesAt(target, name, offset);

                expect(frames.map((frame) => [frame.name, frame.source, frame.line, frame.column])).to.deep.equal([
                    [inlined, {name: path.basename(module), path: module}, 1, column],
                    [name, {name: path.basename(module), path: module}, 1, column],
                ]);
                const rows = [await session.variableRows(frames[0].id), await session.variableRows(frames[1].id)];

                const other = await attached(intact);
                const intactFrames = await other.session.framesAt(other.target, name, offset);
                expect(rows).to.deep.equal([
                    await other.session.variableRows(intactFrames[0].id), await other.session.variableRows(intactFrames[1].id),
                ]);
            });
        }
    });

    describe('breakpoints set before the module is loaded', function () {
        /** How often a breakpoint was set: by the request, and again when V8 has parsed the module. */
        async function timesSet(module: string): Promise<number[]> {
            const target = new FakeCdpTarget(fixture(module), false);
            const {session} = await attached(module, true, target);
            const count = () => target.count('Debugger.setBreakpoint') + target.count('Debugger.setBreakpointByUrl');

            await session.request('setBreakpoints', {source: {path: '/src/wasm_debug.c'}, breakpoints: [{line: 21}]});
            const byRequest = count();
            target.parseScript();
            target.pause('add', 0x2, 'instrumentation');
            await waitFor('the program goes on', () => target.count('Debugger.resume') > 0);
            return [byRequest, count() - byRequest];
        }

        it('are set again in an intact module', async function () {
            expect(await timesSet('c-dwarf5-O0')).to.deep.equal([1, 1]);
        });

        it('are not set again when no line table was read', async function () {
            expect(await timesSet('broken/line-table')).to.deep.equal([1, 0]);
        });
    });
});
