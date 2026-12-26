import {expect} from 'chai';
import {
    clearLsModuleCache,
    fakeByte,
    FakeWebview,
    fileUri,
    Harness,
    logChannel,
    makeHarness,
    Posted,
    RemoteDocumentSession,
    sessionModule,
    settle,
    totalStarts,
} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

/**
 * The relay between one webview and the language server: what it forwards, what it refuses, and the rule that every
 * request the webview makes is answered exactly once, on success and on failure.
 *
 * The wire is a fake client over an in-memory server (see languageServerKit): `vscode-jsonrpc` is not a dependency
 * of the extension yet, and what is pinned here is the relay, not the framing.
 */
describe('remote document session', function () {
    let vscode: VscodeMock;
    let harness: Harness;
    let webview: FakeWebview;
    let session: RemoteDocumentSession;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
        harness = makeHarness();
        webview = new FakeWebview();
        session = newSession();
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    function newSession(target: FakeWebview = webview): RemoteDocumentSession {
        return sessionModule().createRemoteDocumentSession({
            host: harness.host,
            webview: target,
            uri: fileUri('/work/app.elf'),
            fileName: 'app.elf',
        });
    }

    async function openAndSettle(): Promise<void> {
        const outcome = await session.open();
        expect(outcome).to.deep.equal({kind: 'serving'});
        await settle();
    }

    async function send(message: Posted): Promise<void> {
        await session.handleMessage(message);
        await settle();
    }

    describe('opening', function () {
        it('posts starting, opening, then load-remote on the first open in a window', async function () {
            await openAndSettle();

            expect(webview.types()).to.deep.equal(['remote-status', 'remote-status', 'load-remote']);
            expect(webview.posted[0]).to.include({phase: 'starting', fileName: 'app.elf'});
            expect(webview.posted[1]).to.include({phase: 'opening', fileName: 'app.elf'});
        });

        it('skips "starting" when the server is already running', async function () {
            await openAndSettle();
            const second = new FakeWebview();

            await newSession(second).open();
            await settle();

            expect(second.types()).to.deep.equal(['remote-status', 'load-remote']);
            expect(second.posted[0]).to.include({phase: 'opening'});
        });

        it('opens the file by its local path and describes it in load-remote', async function () {
            await openAndSettle();

            expect(harness.server.requestsFor('hexana/open')).to.deep.equal([{path: '/work/app.elf'}]);
            const load = webview.ofType('load-remote')[0];
            expect(load.fileName).to.equal('app.elf');
            expect(load.filePath).to.equal('/work/app.elf');
            expect(load.open.fileSize).to.equal(4096);
            expect(load.open.format.label).to.equal('ELF 64-bit');
            // The fixed Sections tab depends on it: relayed as the server sent it.
            expect(load.open.format.structureTab).to.equal(false);
        });

        it('relays format.structureTab = true for a core Wasm file', async function () {
            harness.server.model.formatLabel = 'WebAssembly';
            harness.server.model.structureTab = true;
            await openAndSettle();

            expect(webview.ofType('load-remote')[0].open.format).to.deep.equal({label: 'WebAssembly', structureTab: true});
        });

        it('reports an unavailable server without posting load-remote', async function () {
            harness.java.result = {kind: 'notFound'};

            const outcome = await session.open();

            expect(outcome).to.deep.equal({
                kind: 'unavailable',
                reason: 'no Java runtime found (set hexana.languageServer.javaHome or JAVA_HOME)',
            });
            expect(webview.ofType('load-remote')).to.have.length(0);
            expect(harness.server.requestsFor('hexana/open')).to.have.length(0);
        });
    });

    describe('open failure', function () {
        const cases = [
            {kind: 'ioError', serverMessage: 'Permission denied', shown: 'Permission denied'},
            {kind: 'fileGone', serverMessage: 'ENOENT', shown: 'the file no longer exists'},
            {kind: 'tooLarge', serverMessage: 'File is too large for this server', shown: 'File is too large for this server'},
            {kind: 'tabFailed', serverMessage: 'java.lang.IllegalStateException: x', shown: 'internal error, see the log'},
        ];

        for (const {kind, serverMessage, shown} of cases) {
            it(`posts remote-open-failed for ${kind} with the ux wording`, async function () {
                harness.server.failNext('hexana/open', kind, serverMessage);

                const outcome = await session.open();
                await settle();

                expect(outcome).to.deep.equal({kind: 'openFailed', error: {kind, message: shown}});
                expect(webview.ofType('remote-open-failed')).to.have.length(1);
                expect(webview.ofType('remote-open-failed')[0]).to.include({kind, message: shown});
                expect(webview.ofType('load-remote')).to.have.length(0);
            });
        }

        it('opens again on remote-retry-open', async function () {
            harness.server.failNext('hexana/open', 'ioError', 'Permission denied');
            await session.open();
            await settle();

            await send({type: 'remote-retry-open'});

            expect(webview.ofType('load-remote')).to.have.length(1);
            expect(webview.ofType('remote-status').map((message) => message.phase)).to.include('opening');
            expect(harness.server.requestsFor('hexana/open')).to.have.length(2);
        });
    });

    describe('byte ranges', function () {
        it('answers read-byte-range with exactly one byte-range-content holding the bytes', async function () {
            await openAndSettle();

            await send({type: 'read-byte-range', requestId: 'b1', offset: 10, length: 20});

            const replies = webview.ofType('byte-range-content');
            expect(replies).to.have.length(1);
            expect(replies[0].requestId).to.equal('b1');
            expect(replies[0].error).to.equal(undefined);
            expect(Buffer.isBuffer(replies[0].data), 'a Buffer does not survive postMessage').to.equal(false);
            expect(replies[0].data).to.be.instanceOf(Uint8Array);
            expect(Array.from(replies[0].data as Uint8Array))
                .to.deep.equal(Array.from({length: 20}, (_, i) => fakeByte(10 + i)));
            expect(harness.server.requestsFor('hexana/readRange')).to.deep.equal([{docId: 'd1', offset: 10, length: 20}]);
        });

        it('answers a failed read with exactly one byte-range-content carrying an error', async function () {
            await openAndSettle();
            harness.server.failNext('hexana/readRange', 'ioError', 'disk gone');

            await send({type: 'read-byte-range', requestId: 'b2', offset: 0, length: 16});

            const replies = webview.ofType('byte-range-content');
            expect(replies).to.have.length(1);
            expect(replies[0].requestId).to.equal('b2');
            expect(replies[0].data).to.equal(undefined);
            expect(replies[0].error).to.be.a('string').and.include('disk gone');
        });

        it('answers an out-of-range read with an error reply, not silence', async function () {
            await openAndSettle();

            await send({type: 'read-byte-range', requestId: 'b3', offset: 999_999, length: 16});

            expect(webview.ofType('byte-range-content')).to.have.length(1);
            expect(webview.ofType('byte-range-content')[0].error).to.be.a('string');
        });

        it('answers a search with exactly one search-bytes-result', async function () {
            await openAndSettle();

            await send({type: 'search-bytes', requestId: 's1', pattern: [1, 2, 3], from: 10, reverse: false});

            const replies = webview.ofType('search-bytes-result');
            expect(replies).to.have.length(1);
            expect(replies[0]).to.include({requestId: 's1', offset: 11});
            expect(harness.server.requestsFor('hexana/search')).to.deep.equal([
                {docId: 'd1', pattern: Buffer.from([1, 2, 3]).toString('base64'), from: 10, reverse: false},
            ]);
        });

        it('accepts a Uint8Array pattern, as the webview may send one', async function () {
            await openAndSettle();

            await send({type: 'search-bytes', requestId: 's2', pattern: new Uint8Array([0xde, 0xad]), from: 0, reverse: true});

            expect(harness.server.requestsFor('hexana/search')[0].pattern).to.equal(Buffer.from([0xde, 0xad]).toString('base64'));
            expect(webview.ofType('search-bytes-result')).to.have.length(1);
        });

        it('answers a failed search with exactly one search-bytes-result carrying an error', async function () {
            await openAndSettle();
            harness.server.failNext('hexana/search', 'fileChanged', 'The file changed on disk');

            await send({type: 'search-bytes', requestId: 's3', pattern: [1], from: 0, reverse: false});

            const replies = webview.ofType('search-bytes-result');
            expect(replies).to.have.length(1);
            expect(replies[0].offset).to.equal(undefined);
            expect(replies[0].error).to.be.a('string').and.include('The file changed on disk');
        });

        it('answers many concurrent requests once each', async function () {
            await openAndSettle();
            harness.server.failNext('hexana/readRange', 'ioError', 'one of them fails');

            await Promise.all(Array.from({length: 8}, (_, i) =>
                session.handleMessage({type: 'read-byte-range', requestId: `c${i}`, offset: i * 16, length: 16})));
            await settle();

            const ids = webview.ofType('byte-range-content').map((reply) => reply.requestId as string).sort();
            expect(ids).to.deep.equal(Array.from({length: 8}, (_, i) => `c${i}`).sort());
        });
    });

    describe('remote-request relay', function () {
        it('relays exactly the four whitelisted methods', function () {
            expect([...sessionModule().REMOTE_REQUEST_METHODS]).to.have.members([
                'hexana/structure', 'hexana/tabs', 'hexana/tab', 'hexana/tableRows',
            ]);
        });

        it('answers each whitelisted method with exactly one remote-response, injecting the docId', async function () {
            await openAndSettle();
            const calls: Array<[string, Posted]> = [
                ['hexana/structure', {}],
                ['hexana/tabs', {}],
                ['hexana/tab', {placeholderId: '0:Symbols'}],
                ['hexana/tableRows', {tabId: '0:Symbols', from: 0, count: 5000}],
            ];

            for (const [index, [method, params]] of calls.entries()) {
                await send({type: 'remote-request', requestId: `q${index}`, method, params});
            }

            const replies = webview.ofType('remote-response');
            expect(replies.map((reply) => reply.requestId)).to.deep.equal(['q0', 'q1', 'q2', 'q3']);
            for (const reply of replies) {
                expect(reply.error, String(reply.requestId)).to.equal(undefined);
                expect(reply.result, String(reply.requestId)).to.not.equal(undefined);
            }
            expect(replies[3].result.rows).to.have.length(3);
            for (const [method] of calls) {
                expect(harness.server.requestsFor(method)[0].docId, method).to.equal('d1');
            }
        });

        it('replaces a docId the webview supplies with its own', async function () {
            await openAndSettle();

            await send({
                type: 'remote-request', requestId: 'q', method: 'hexana/tab', params: {docId: 'd99', placeholderId: '0:Symbols'},
            });

            expect(harness.server.requestsFor('hexana/tab')).to.deep.equal([{docId: 'd1', placeholderId: '0:Symbols'}]);
            expect(webview.ofType('remote-response')[0].error).to.equal(undefined);
        });

        it('refuses every other method with one error reply and never reaches the server', async function () {
            await openAndSettle();
            const before = harness.server.received.length;
            const refused = [
                'hexana/open', 'hexana/close', 'hexana/readRange', 'hexana/search', 'initialize', 'shutdown', 'exit',
                'workspace/executeCommand', '$/cancelRequest', '', 'hexana/structure ',
            ];

            for (const [index, method] of refused.entries()) {
                await send({type: 'remote-request', requestId: `x${index}`, method, params: {docId: 'd1'}});
            }

            const replies = webview.ofType('remote-response');
            expect(replies).to.have.length(refused.length);
            for (const reply of replies) {
                expect(reply.result, String(reply.requestId)).to.equal(undefined);
                expect(reply.error.kind, String(reply.requestId)).to.equal('methodNotAllowed');
                expect(reply.error.message).to.be.a('string').and.not.equal('');
            }
            expect(harness.server.received.length).to.equal(before);
        });

        it('turns an application error into the error field of the same reply', async function () {
            await openAndSettle();
            harness.server.failNext('hexana/tab', 'tabFailed', 'boom');

            await send({type: 'remote-request', requestId: 'q', method: 'hexana/tab', params: {placeholderId: '0:Symbols'}});

            const replies = webview.ofType('remote-response');
            expect(replies).to.have.length(1);
            expect(replies[0].requestId).to.equal('q');
            expect(replies[0].result).to.equal(undefined);
            expect(replies[0].error).to.deep.equal({kind: 'tabFailed', message: 'boom'});
        });

        it('logs a failed relay request as "<method> failed: <kind>: <message>"', async function () {
            await openAndSettle();
            harness.server.failNext('hexana/tableRows', 'tabFailed', 'rows exploded');

            await send({type: 'remote-request', requestId: 'q', method: 'hexana/tableRows', params: {tabId: '0:Symbols', from: 0, count: 1}});

            expect(logChannel(vscode)!.lines).to.include('hexana/tableRows failed: tabFailed: rows exploded');
        });

        it('turns a failure that is not an application error into an internal error reply', async function () {
            await openAndSettle();
            harness.server.failNextWith('hexana/tabs', Object.assign(new Error('Connection is closed.'), {code: -32097}));

            await send({type: 'remote-request', requestId: 'q', method: 'hexana/tabs', params: {}});

            const replies = webview.ofType('remote-response');
            expect(replies).to.have.length(1);
            expect(replies[0].error.kind).to.equal('internal');
            expect(replies[0].error.message).to.be.a('string').and.not.equal('');
        });

        it('does not own messages that are not part of the remote protocol', async function () {
            await openAndSettle();

            expect(await session.handleMessage({type: 'tab-selected', tabName: 'Symbols'})).to.equal(false);
            expect(await session.handleMessage({type: 'open-url', url: 'https://example.com'})).to.equal(false);
            expect(await session.handleMessage({type: 'remote-request', requestId: 'q', method: 'hexana/tabs', params: {}}))
                .to.equal(true);
        });
    });

    describe('webview actions', function () {
        it('reveals the log on remote-show-log', async function () {
            await openAndSettle();

            expect(await session.handleMessage({type: 'remote-show-log'})).to.equal(true);

            expect(logChannel(vscode)!.shown).to.be.greaterThan(0);
        });

        it('restarts the server on remote-restart-server', async function () {
            await openAndSettle();
            const starts = totalStarts(harness);

            expect(await session.handleMessage({type: 'remote-restart-server'})).to.equal(true);
            await settle(10);

            expect(totalStarts(harness)).to.be.greaterThan(starts);
        });
    });

    describe('disposal', function () {
        it('sends hexana/close for its document and stops posting', async function () {
            await openAndSettle();
            const postedBefore = webview.posted.length;

            await session.dispose();
            await send({type: 'read-byte-range', requestId: 'late', offset: 0, length: 16});

            expect(harness.server.closedDocIds).to.deep.equal(['d1']);
            expect(webview.posted.length).to.equal(postedBefore);
        });

        it('cancels requests in flight and posts no reply for them', async function () {
            await openAndSettle();
            harness.server.hold('hexana/tab');
            await send({type: 'remote-request', requestId: 'slow', method: 'hexana/tab', params: {placeholderId: '0:Symbols'}});
            expect(webview.ofType('remote-response')).to.have.length(0);

            await session.dispose();
            await settle();

            expect(harness.server.cancelled).to.deep.equal(['hexana/tab']);
            expect(webview.ofType('remote-response')).to.have.length(0);
            expect(harness.server.closedDocIds).to.deep.equal(['d1']);
        });

        it('logs a failed close and still disposes', async function () {
            await openAndSettle();
            harness.server.failNext('hexana/close', 'ioError', 'boom');

            await session.dispose();

            expect(logChannel(vscode)?.lines).to.include('hexana/close failed: ioError: boom');
        });

        it('does not cancel an open in flight, and closes the document it answers with', async function () {
            harness.server.hold('hexana/open');
            const opened = session.open();
            await settle();

            await session.dispose();
            harness.server.releaseHeld('hexana/open');
            await opened;

            // The server can register a document and still answer "cancelled", and nothing could close that one.
            expect(harness.server.cancelled).to.deep.equal([]);
            expect(harness.server.closedDocIds).to.deep.equal(['d1']);
            expect(webview.ofType('load-remote')).to.have.length(0);
        });

        it('closes only its own document', async function () {
            await openAndSettle();
            const secondWebview = new FakeWebview();
            const second = newSession(secondWebview);
            await second.open();
            await settle();

            await session.dispose();

            expect(harness.server.closedDocIds).to.deep.equal(['d1']);
            expect(harness.server.openDocIds()).to.deep.equal(['d2']);
            await second.dispose();
        });
    });

    describe('file changes', function () {
        it('reports a modified file, reopens it and posts a new load-remote', async function () {
            await openAndSettle();

            harness.server.notify('hexana/documentChanged', {docId: 'd1', reason: 'modified'});
            await settle(10);

            const types = webview.types();
            const changed = types.indexOf('remote-document-changed');
            expect(changed, types.join(', ')).to.be.greaterThan(-1);
            expect(webview.ofType('remote-document-changed')[0].reason).to.equal('modified');
            expect(harness.server.requestsFor('hexana/open')).to.have.length(2);
            expect(webview.ofType('load-remote')).to.have.length(2);
            expect(types.lastIndexOf('load-remote')).to.be.greaterThan(changed);
            expect(webview.ofType('load-remote')[1].filePath).to.equal('/work/app.elf');
        });

        it('reopens a truncated file the same way', async function () {
            await openAndSettle();

            harness.server.notify('hexana/documentChanged', {docId: 'd1', reason: 'truncated'});
            await settle(10);

            expect(webview.ofType('remote-document-changed')[0].reason).to.equal('truncated');
            expect(webview.ofType('load-remote')).to.have.length(2);
        });

        it('serves requests for the reopened document under its new id', async function () {
            await openAndSettle();
            harness.server.notify('hexana/documentChanged', {docId: 'd1', reason: 'modified'});
            await settle(10);

            await send({type: 'read-byte-range', requestId: 'again', offset: 0, length: 4});

            const reply = webview.ofType('byte-range-content').find((message) => message.requestId === 'again')!;
            expect(reply.error).to.equal(undefined);
            expect(harness.server.requestsFor('hexana/readRange').pop().docId).to.equal('d2');
        });

        it('reports a deleted file and does not reopen it', async function () {
            await openAndSettle();

            harness.server.notify('hexana/documentChanged', {docId: 'd1', reason: 'deleted'});
            await settle(10);

            expect(webview.ofType('remote-document-changed')[0].reason).to.equal('deleted');
            expect(harness.server.requestsFor('hexana/open')).to.have.length(1);
            expect(webview.ofType('load-remote')).to.have.length(1);
        });

        /**
         * Between `remote-document-changed` (or a server stop) and the next `load-remote`, the old view may still ask
         * for bytes and tables. The session has no document id then: it refuses such a request locally with
         * `fileChanged`, or holds it until the reopen, but never sends it to the server without a `docId`.
         */
        async function sendDuringReopen(): Promise<void> {
            await send({type: 'read-byte-range', requestId: 'gap-read', offset: 0, length: 16});
            await send({type: 'search-bytes', requestId: 'gap-search', pattern: [1, 2], from: 0, reverse: false});
            await send({type: 'remote-request', requestId: 'gap-tabs', method: 'hexana/tabs', params: {}});
        }

        function expectNoRequestWithoutDocId(): void {
            for (const entry of harness.server.received) {
                if (entry.method === 'hexana/open' || entry.method.startsWith('workspace/')) continue;
                expect(entry.params?.docId, `${entry.method} reached the server without a docId`).to.be.a('string');
            }
        }

        /** Each gap request is answered exactly once: a local fileChanged refusal, or a reply under the new document. */
        function expectEachGapRequestAnsweredCleanly(newDocId: string): void {
            const read = webview.ofType('byte-range-content').filter((m) => m.requestId === 'gap-read');
            const search = webview.ofType('search-bytes-result').filter((m) => m.requestId === 'gap-search');
            const tabs = webview.ofType('remote-response').filter((m) => m.requestId === 'gap-tabs');
            expect([read.length, search.length, tabs.length], 'one reply each').to.deep.equal([1, 1, 1]);

            if (tabs[0].error) {
                expect(tabs[0].error.kind, 'a refused remote-request carries fileChanged').to.equal('fileChanged');
            } else {
                expect(harness.server.requestsFor('hexana/tabs').map((p) => p.docId)).to.include(newDocId);
            }
            if (read[0].error === undefined) {
                expect(harness.server.requestsFor('hexana/readRange').map((p) => p.docId)).to.include(newDocId);
            }
            if (search[0].error === undefined) {
                expect(harness.server.requestsFor('hexana/search').map((p) => p.docId)).to.include(newDocId);
            }
        }

        it('never sends a request without a docId between document-changed and the next load-remote', async function () {
            await openAndSettle();
            harness.server.hold('hexana/open');
            harness.server.notify('hexana/documentChanged', {docId: 'd1', reason: 'modified'});
            await settle(10);
            expect(webview.ofType('load-remote'), 'the reopen is held').to.have.length(1);

            await sendDuringReopen();
            expectNoRequestWithoutDocId();

            harness.server.releaseHeld('hexana/open');
            await settle(20);
            expect(webview.ofType('load-remote')).to.have.length(2);
            expectNoRequestWithoutDocId();
            expectEachGapRequestAnsweredCleanly('d2');
        });

        it('never sends a request without a docId between a server stop and the next load-remote', async function () {
            await openAndSettle();
            harness.client().crash();
            // Set after the crash: the fake server forgets its holds when it dies.
            harness.server.hold('hexana/open');
            await settle(10);
            expect(webview.ofType('remote-server-stopped')).to.have.length(1);

            await sendDuringReopen();
            expectNoRequestWithoutDocId();

            harness.server.releaseHeld('hexana/open');
            await settle(20);
            expectNoRequestWithoutDocId();
            const loads = webview.ofType('load-remote');
            expect(loads.length).to.be.greaterThan(1);
            expectEachGapRequestAnsweredCleanly(loads[loads.length - 1].open.docId);
        });

        it('ignores a change of another document', async function () {
            await openAndSettle();

            harness.server.notify('hexana/documentChanged', {docId: 'd77', reason: 'modified'});
            await settle(10);

            expect(webview.ofType('remote-document-changed')).to.have.length(0);
            expect(harness.server.requestsFor('hexana/open')).to.have.length(1);
        });
    });
});
