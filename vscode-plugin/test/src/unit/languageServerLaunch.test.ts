import * as path from 'path';
import {expect} from 'chai';
import {clearLsModuleCache, makeHarness} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

/** How the controller starts and stops the server process. */
describe('language server launch', function () {
    let vscode: VscodeMock;

    beforeEach(function () {
        vscode = installVscodeMock();
        clearLsModuleCache();
    });

    afterEach(function () {
        vscode.restore();
        clearLsModuleCache();
    });

    it('creates no client until the first eligible open', function () {
        const harness = makeHarness();

        expect(harness.clients).to.have.length(0);
        expect(harness.host.state).to.equal('idle');
        expect(harness.host.isRunning).to.equal(false);
    });

    it('launches the discovered java with the server jars and --stdio, without a shell', async function () {
        const harness = makeHarness();
        harness.java.result = {kind: 'ok', path: '/jdk/bin/java', version: 25};

        await harness.host.ensureServer();

        expect(harness.launches).to.have.length(1);
        const launch = harness.launches[0];
        expect(launch.command).to.equal('/jdk/bin/java');
        // The version property is checked on its own below; the rest of the line is pinned in order.
        expect(launch.args.filter((arg) => !arg.startsWith('-Dhexana.version='))).to.deep.equal([
            '-XX:+UseSerialGC',
            '-XX:MaxRAMPercentage=25',
            '-XX:+ExitOnOutOfMemoryError',
            '-cp',
            path.join(harness.deps.extensionPath, 'server', 'lib', '*'),
            'org.jetbrains.hexana.lsp.MainKt',
            '--stdio',
        ]);
    });

    it('passes the extension version to the server, so serverInfo.version is not "dev" in the packaged launch', async function () {
        const harness = makeHarness();

        await harness.host.ensureServer();

        const args = harness.launches[0].args;
        const versionArgs = args.filter((arg) => arg.startsWith('-Dhexana.version='));
        expect(versionArgs).to.deep.equal([`-Dhexana.version=${harness.deps.extensionVersion}`]);
        // A JVM option: it must come before the main class, or it reaches main() as a program argument.
        expect(args.indexOf(versionArgs[0])).to.be.lessThan(args.indexOf('org.jetbrains.hexana.lsp.MainKt'));
    });

    it('stops the client on dispose, which is what deactivate does', async function () {
        const harness = makeHarness();
        await harness.host.ensureServer();

        await harness.host.dispose();

        expect(harness.client().stopCalls).to.equal(1);
        expect(harness.host.isRunning).to.equal(false);
    });

    it('does not spawn anything when disposed before the first open', async function () {
        const harness = makeHarness();

        await harness.host.dispose();

        expect(harness.clients).to.have.length(0);
    });

    it('does not mistake its own stop for a crash', async function () {
        const harness = makeHarness();
        await harness.host.ensureServer();

        await harness.host.dispose();

        expect(vscode.warnings).to.deep.equal([]);
        expect(harness.clients).to.have.length(1);
        expect(harness.clients[0].startCalls).to.equal(1);
    });
});
