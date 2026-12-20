import {expect} from 'chai';
import {fallbackReasons, FallbackCause} from './languageServerKit';
import {installVscodeMock, VscodeMock} from './vscode-mock';

describe('fallback reasons', function () {
    let vscode: VscodeMock;

    beforeEach(function () {
        vscode = installVscodeMock();
    });

    afterEach(function () {
        vscode.restore();
    });

    const remote = ' on build-box (ssh-remote)';

    const cases: Array<{ name: string; cause: FallbackCause; local: string; remote: string }> = [
        {
            name: 'no Java found',
            cause: {kind: 'notFound'},
            local: 'no Java runtime found (set hexana.languageServer.javaHome or JAVA_HOME)',
            remote: `no Java runtime found${remote} (set hexana.languageServer.javaHome or JAVA_HOME)`,
        },
        {
            name: 'Java too old',
            cause: {kind: 'tooOld', path: '/usr/lib/jvm/java-21', version: 21},
            local: 'Java 21 found at /usr/lib/jvm/java-21, Java 22 or later is required',
            remote: `Java 21 found at /usr/lib/jvm/java-21${remote}, Java 22 or later is required`,
        },
        {
            name: 'javaHome without bin/java',
            cause: {kind: 'invalidJavaHome', path: '/empty'},
            local: 'hexana.languageServer.javaHome does not contain bin/java',
            remote: `hexana.languageServer.javaHome does not contain bin/java${remote}`,
        },
    ];

    for (const {name, cause, local, remote: remoteText} of cases) {
        it(`${name}: no place locally, the host in a remote window`, function () {
            const {fallbackReason, remotePlace} = fallbackReasons();

            expect(fallbackReason(cause, remotePlace(vscode.env.remoteName, 'build-box'))).to.equal(local);

            vscode.env.remoteName = 'ssh-remote';
            expect(fallbackReason(cause, remotePlace(vscode.env.remoteName, 'build-box'))).to.equal(remoteText);
        });
    }

    it('names the remote host as " on <hostname> (<remoteName>)"', function () {
        const {remotePlace} = fallbackReasons();

        expect(remotePlace(undefined, 'build-box')).to.equal('');
        expect(remotePlace('ssh-remote', 'build-box')).to.equal(' on build-box (ssh-remote)');
        expect(remotePlace('wsl', 'laptop')).to.equal(' on laptop (wsl)');
    });

    it('states the reasons that are not about Java the same everywhere', function () {
        const {fallbackReason} = fallbackReasons();

        for (const place of ['', remote]) {
            expect(fallbackReason({kind: 'serverFilesMissing'}, place))
                .to.equal('the server files are missing from this installation; reinstall the extension');
            expect(fallbackReason({kind: 'exitedDuringStart', exitCode: 1}, place))
                .to.equal('the server exited during start-up (exit code 1)');
            expect(fallbackReason({kind: 'exitedDuringStart', exitCode: 137}, place))
                .to.equal('the server exited during start-up (exit code 137)');
            expect(fallbackReason({kind: 'initializeTimeout'}, place))
                .to.equal('the server did not respond within 20 seconds');
            expect(fallbackReason({kind: 'protocolMismatch'}, place))
                .to.equal('the server version does not match the extension; reinstall the extension');
        }
    });

    it('has no trailing period in any reason: the templates add it', function () {
        const {fallbackReason} = fallbackReasons();
        const everyCause: FallbackCause[] = [
            ...cases.map((entry) => entry.cause),
            {kind: 'serverFilesMissing'},
            {kind: 'exitedDuringStart', exitCode: 2},
            {kind: 'initializeTimeout'},
            {kind: 'protocolMismatch'},
            {kind: 'crashLoop'},
        ];

        for (const cause of everyCause) {
            expect(fallbackReason(cause, remote), cause.kind).to.not.match(/\.$/);
        }
    });

    it('builds the warning and the badge tooltips from a reason', function () {
        const {unavailableWarning, fallbackTooltip, ON_REQUEST_TOOLTIP, CRASH_LOOP_WARNING} = fallbackReasons();

        expect(unavailableWarning('no Java runtime found (set hexana.languageServer.javaHome or JAVA_HOME)')).to.equal(
            'Hexana language server is unavailable: no Java runtime found (set hexana.languageServer.javaHome or ' +
            'JAVA_HOME). Files open in the built-in viewer.',
        );
        expect(fallbackTooltip('the server did not respond within 20 seconds'))
            .to.equal('The Hexana language server is unavailable: the server did not respond within 20 seconds.');
        expect(ON_REQUEST_TOOLTIP)
            .to.equal('Opened in the built-in viewer on request. Reopen the file to use the language server.');
        expect(CRASH_LOOP_WARNING).to.equal(
            'The Hexana language server stopped after repeated crashes. New files open in the built-in viewer.',
        );
    });
});
