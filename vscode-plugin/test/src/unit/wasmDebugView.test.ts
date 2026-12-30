import * as fs from 'fs';
import * as path from 'path';
import {expect} from 'chai';
import {CHANNEL, codeStart, DebugHarness, extensionLib, fixture, isExtensionLibBuilt, letEventsPass, waitFor} from './debug-harness';

/** What an LLDB session says about debug info that Hexana could not read. */
describe('Wasm debug view', function () {
    this.timeout(30000);

    const PAUSE = 0x42;

    let harness: DebugHarness;
    let updates: any[];

    before(function () {
        if (!isExtensionLibBuilt()) this.skip();
    });

    beforeEach(function () {
        harness = new DebugHarness();
        updates = [];
        harness.load('WasmDebugView').registerWasmDebugView(harness.context);
        harness.viewProviders[0].resolveWebviewView({
            visible: true,
            onDidChangeVisibility: () => ({dispose: () => undefined}),
            webview: {postMessage: (message: any) => { if (message.type === 'update') updates.push(message.state); }},
        });
    });

    afterEach(function () {
        harness.dispose();
    });

    /** A session that is paused in `add` whenever somebody asks. */
    function track(module: string, configuration: Record<string, unknown> = {}) {
        const file = fixture(module);
        const pc = `0x4000${(codeStart(file) + PAUSE).toString(16).padStart(12, '0')}`;
        const session = {
            id: module,
            type: 'wasm',
            configuration: {request: 'launch', runtime: 'wasmtime', _wasmtimeGdbPort: 1, wasmFile: file, ...configuration},
            customRequest: async (command: string) => command === 'stackTrace'
                ? {stackFrames: [{id: 1, name: 'add', instructionPointerReference: pc}]}
                : {result: ''},
        };
        const tracker = harness.trackerFactories[0].createDebugAdapterTracker(session);
        return {
            respond: async (command: string, success: boolean) => {
                tracker.onDidSendMessage({type: 'response', command, success});
                await letEventsPass();
            },
            stop: async () => {
                tracker.onDidSendMessage({type: 'event', event: 'stopped', body: {threadId: 1}});
                await letEventsPass();
            },
            /** The category that VS Code gets for an output event. It shows "important" as a notification. */
            categoryOf: (output: string, category = 'important'): string => {
                const message = {type: 'event', event: 'output', body: {category, output}};
                tracker.onDidSendMessage(message);
                expect(message.body.output).to.equal(output);
                return message.body.category;
            },
            end: () => tracker.onWillStopSession(),
        };
    }

    const text = (module: string): string =>
        `Debug info of ${path.basename(module)}.wasm is incomplete. Hexana could not read part of it. ` +
        'LLDB reads debug info on its own. If it cannot read this part either, line breakpoints and variables may not work.';

    function linesWithCause(module: string): string[] {
        const bytes = new Int8Array(fs.readFileSync(fixture(module)));
        const {logLine} = extensionLib().SourceLocationResolver.load(bytes, `${path.basename(module)}.wasm`, true);
        return harness.log.filter((line) => line.includes(logLine));
    }

    for (const module of ['broken/unsupported-form', 'broken/line-table']) {
        for (const command of ['launch', 'attach']) {
            it(`tells about ${module} once after a successful ${command}, without a stop`, async function () {
                const session = track(module, {request: command});
                await session.respond('initialize', true);
                expect(harness.warnings).to.deep.equal([]);

                await session.respond(command, true);
                expect(harness.warnings).to.deep.equal([{message: text(module), buttons: ['Show Output']}]);
                expect(linesWithCause(module)).to.have.length(1);
                expect(harness.openedChannels).to.deep.equal([]);

                await session.stop();
                expect(harness.warnings).to.have.length(1);
                expect(linesWithCause(module)).to.have.length(1);
                session.end();
            });
        }
    }

    it('opens the output channel', async function () {
        harness.clicksButton = true;
        const session = track('broken/unsupported-form', {runtime: 'wamr'});
        await session.respond('launch', true);

        await waitFor('the channel is opened', () => harness.openedChannels.length > 0);
        expect(harness.openedChannels).to.deep.equal([CHANNEL]);
        expect(harness.channels).to.deep.equal([CHANNEL]);
        session.end();
    });

    it('says nothing after a failed launch or attach', async function () {
        for (const command of ['launch', 'attach']) {
            const session = track('broken/unsupported-form', {request: command});
            await session.respond(command, false);
            session.end();
        }
        expect(harness.warnings).to.deep.equal([]);
        expect(harness.log).to.deep.equal([]);
    });

    it('leaves the message to the adapter in a Node.js session', async function () {
        const session = track('broken/unsupported-form', {runtime: 'nodejs'});
        await session.respond('launch', true);
        session.end();
        expect(harness.warnings).to.deep.equal([]);
    });

    for (const module of ['c-dwarf5-O0', 'broken/unsupported-form', 'broken/line-table']) {
        it(`shows the instructions of ${module}`, async function () {
            const session = track(module);
            await session.respond('launch', true);
            await session.stop();

            const offset = codeStart(fixture(module)) + PAUSE;
            expect(updates.map((state) => state.pauseOffset)).to.deep.equal([offset]);
            expect(updates[0].rows.map((row: any) => row.offset)).to.include(offset);
            if (module === 'c-dwarf5-O0') expect(harness.warnings).to.deep.equal([]);
            session.end();
        });
    }

    describe('warning of LLDB about an unknown form', function () {
        const LLDB_WARNING = 'warning: (wasm32) wasm-0(0x4000000000000000) unsupported DW_FORM value: 0x7e';

        it('is not a second notification, before and after the launch response', async function () {
            const session = track('broken/unsupported-form');
            expect(session.categoryOf(LLDB_WARNING)).to.equal('console');
            await session.respond('launch', true);
            expect(session.categoryOf(LLDB_WARNING)).to.equal('console');
            expect(harness.warnings).to.have.length(1);
            session.end();
        });

        it('stays a notification when Hexana has no warning of its own', function () {
            for (const configuration of [{}, {request: 'attach', wasmFile: undefined}]) {
                const session = track('c-dwarf5-O0', configuration);
                expect(session.categoryOf(LLDB_WARNING)).to.equal('important');
                session.end();
            }
        });

        it('does not affect other output', function () {
            const session = track('broken/unsupported-form');
            expect(session.categoryOf('error: connection lost')).to.equal('important');
            expect(session.categoryOf(LLDB_WARNING, 'stdout')).to.equal('stdout');
            session.end();
        });
    });

    it('tells about the debug info although the module index fails',async function () {
        const lib = extensionLib();
        const original = lib.createWasmModuleIndex;
        lib.createWasmModuleIndex = () => { throw new Error('no index'); };
        try {
            expect(() => lib.createWasmModuleIndex()).to.throw('no index');
            const session = track('broken/unsupported-form');
            await session.respond('launch', true);
            expect(harness.warnings.map((warning) => warning.message)).to.deep.equal([text('broken/unsupported-form')]);
            session.end();
        } finally {
            lib.createWasmModuleIndex = original;
        }
    });
});
