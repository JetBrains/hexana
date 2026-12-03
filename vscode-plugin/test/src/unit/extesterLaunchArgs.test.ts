import { expect } from 'chai';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { toLoggingOnlyLaunchArgs, writeLoggingOnlyHost } from '../extesterLaunchArgs';

describe('ExTester logging-only launch arguments', () => {
    const host = path.join('/tmp', 'host');
    const testsPath = `--extensionTestsPath=${path.join(host, 'keepalive.js')}`;
    const devPath = `--extensionDevelopmentPath=${host}`;

    it('replaces --disable-telemetry with the extension-test logging-only arguments', () => {
        expect(toLoggingOnlyLaunchArgs(['--no-sandbox', '--disable-telemetry', '--disable-updates'], host))
            .to.deep.equal(['--no-sandbox', '--disable-updates', testsPath, devPath]);
    });

    it('flattens array arguments the way selenium Options.addArguments accepts them', () => {
        expect(toLoggingOnlyLaunchArgs([['--disable-telemetry', '--skip-welcome'], '--skip-release-notes'], host))
            .to.deep.equal(['--skip-welcome', '--skip-release-notes', testsPath, devPath]);
    });

    it('leaves calls without --disable-telemetry untouched', () => {
        expect(toLoggingOnlyLaunchArgs(['--skip-welcome', '--disable-telemetry-foo'], host))
            .to.deep.equal(['--skip-welcome', '--disable-telemetry-foo']);
    });

    it('keeps the paths ExTester hidden window mode already set', () => {
        const own = ['--disable-telemetry', '--hidden-window', '--extensionTestsPath=/x/keepalive.js', '--extensionDevelopmentPath=/x'];
        expect(toLoggingOnlyLaunchArgs(own, host))
            .to.deep.equal(['--hidden-window', '--extensionTestsPath=/x/keepalive.js', '--extensionDevelopmentPath=/x']);
    });

    it('keeps an extension under development and only adds the tests path', () => {
        expect(toLoggingOnlyLaunchArgs(['--disable-telemetry', '--extensionDevelopmentPath=/dev/ext'], host))
            .to.deep.equal(['--extensionDevelopmentPath=/dev/ext', testsPath]);
    });

    it('writes a host whose test runner never settles', async () => {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-logging-only-host-test-'));
        try {
            writeLoggingOnlyHost(dir);
            const pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
            expect(pkg.engines.vscode).to.be.a('string');
            // eslint-disable-next-line @typescript-eslint/no-var-requires
            const runner = require(path.join(dir, 'keepalive.js')) as { run(): Promise<void> };
            const settled = await Promise.race([
                runner.run().then(() => true),
                new Promise<boolean>(resolve => setTimeout(() => resolve(false), 50)),
            ]);
            expect(settled).to.equal(false);
        } finally {
            fs.rmSync(dir, { recursive: true, force: true });
        }
    });
});
