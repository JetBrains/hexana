import * as path from 'path';
import {expect} from 'chai';
import {JavaProbe, javaRuntime} from './languageServerKit';

const HOTSPOT_25 = [
    'Property settings:',
    '    file.encoding = UTF-8',
    '    java.specification.name = Java Platform API Specification',
    '    java.specification.vendor = Oracle Corporation',
    '    java.specification.version = 25',
    '    java.version = 25',
    '    java.vm.name = OpenJDK 64-Bit Server VM',
    '    java.vm.specification.version = 25',
    '',
    'openjdk version "25" 2025-09-16',
].join('\n');

/** A decoy `java.vm.specification.version` line comes first: only `java.specification.version` counts. */
const HOTSPOT_22_WITH_DECOY = [
    'Property settings:',
    '    java.vm.specification.version = 17',
    '    java.specification.version = 22',
    '    java.vm.name = OpenJDK 64-Bit Server VM',
].join('\r\n');

const OPENJ9_22 = [
    'Property settings:',
    '    java.specification.name = Java Platform API Specification',
    '    java.specification.vendor = Oracle Corporation',
    '    java.specification.version = 22',
    '    java.vm.info = JRE 22 Linux amd64-64-Bit Compressed References 20240716_93 (JIT enabled, AOT enabled)',
    '    java.vm.name = Eclipse OpenJ9 VM',
    '    java.vm.vendor = Eclipse OpenJ9',
    '',
    'openjdk version "22.0.2" 2024-07-16',
    'IBM Semeru Runtime Open Edition 22.0.2.0 (build 22.0.2+9)',
    'Eclipse OpenJ9 VM 22.0.2.0 (build openj9-0.46.1, JRE 22 Linux amd64-64-Bit Compressed References, JIT enabled)',
].join('\n');

const JAVA_21 = 'Property settings:\n    java.specification.version = 21\n';
const JAVA_8 = 'Property settings:\n    java.specification.version = 1.8\n';

describe('java runtime: version parsing', function () {
    it('reads java.specification.version as a major number', function () {
        const {parseJavaSpecificationVersion} = javaRuntime();

        expect(parseJavaSpecificationVersion(HOTSPOT_25)).to.equal(25);
        expect(parseJavaSpecificationVersion(HOTSPOT_22_WITH_DECOY)).to.equal(22);
        expect(parseJavaSpecificationVersion(OPENJ9_22)).to.equal(22);
        expect(parseJavaSpecificationVersion(JAVA_21)).to.equal(21);
    });

    it('maps the 1.x scheme to its minor number', function () {
        expect(javaRuntime().parseJavaSpecificationVersion(JAVA_8)).to.equal(8);
    });

    it('returns undefined when there is no specification version', function () {
        const {parseJavaSpecificationVersion} = javaRuntime();

        expect(parseJavaSpecificationVersion('')).to.equal(undefined);
        expect(parseJavaSpecificationVersion('bash: java: command not found')).to.equal(undefined);
        expect(parseJavaSpecificationVersion('    java.specification.version = banana')).to.equal(undefined);
    });

    it('requires Java 22', function () {
        expect(javaRuntime().MIN_JAVA_VERSION).to.equal(22);
    });
});

interface FakeJava {
    /** `java` executable path -> the properties output it prints on stderr. */
    installed: Record<string, string>;
    env?: Record<string, string | undefined>;
    platform?: string;
}

function probeFor(java: FakeJava): JavaProbe & { execCalls: Array<{ file: string; args: string[] }> } {
    const execCalls: Array<{ file: string; args: string[] }> = [];
    return {
        env: java.env ?? {},
        platform: java.platform ?? 'linux',
        isFile: (file) => Object.prototype.hasOwnProperty.call(java.installed, file),
        exec: async (file, args) => {
            execCalls.push({file, args});
            return {stdout: '', stderr: java.installed[file] ?? '', exitCode: 0};
        },
        execCalls,
    };
}

const exe = (home: string, platform = 'linux'): string => path.join(home, 'bin', platform === 'win32' ? 'java.exe' : 'java');

describe('java runtime: discovery', function () {
    it('uses the setting first, then JAVA_HOME, then PATH', async function () {
        const {discoverJava} = javaRuntime();
        const installed = {
            [exe('/setting')]: HOTSPOT_25,
            [exe('/env-home')]: OPENJ9_22,
            [path.join('/on-path', 'java')]: HOTSPOT_22_WITH_DECOY,
        };
        const env = {JAVA_HOME: '/env-home', PATH: ['/elsewhere', '/on-path'].join(path.delimiter)};

        expect(await discoverJava('/setting', probeFor({installed, env})))
            .to.deep.equal({kind: 'ok', path: exe('/setting'), version: 25});
        expect(await discoverJava('', probeFor({installed, env})))
            .to.deep.equal({kind: 'ok', path: exe('/env-home'), version: 22});
        expect(await discoverJava('   ', probeFor({installed, env})))
            .to.deep.equal({kind: 'ok', path: exe('/env-home'), version: 22});
        expect(await discoverJava('', probeFor({installed, env: {PATH: env.PATH}})))
            .to.deep.equal({kind: 'ok', path: path.join('/on-path', 'java'), version: 22});
    });

    it('probes with -XshowSettings:properties -version, without a shell', async function () {
        const probe = probeFor({installed: {[exe('/jdk')]: HOTSPOT_25}});

        await javaRuntime().discoverJava('/jdk', probe);

        expect(probe.execCalls).to.deep.equal([{file: exe('/jdk'), args: ['-XshowSettings:properties', '-version']}]);
    });

    it('reports notFound when nothing is configured and PATH has no java', async function () {
        const probe = probeFor({installed: {}, env: {JAVA_HOME: '', PATH: ['/a', '/b'].join(path.delimiter)}});

        expect(await javaRuntime().discoverJava('', probe)).to.deep.equal({kind: 'notFound'});
        expect(probe.execCalls).to.have.length(0);
    });

    it('reports a setting without bin/java as invalidJavaHome and does not fall through to JAVA_HOME', async function () {
        const installed = {[exe('/env-home')]: HOTSPOT_25};
        const probe = probeFor({installed, env: {JAVA_HOME: '/env-home'}});

        expect(await javaRuntime().discoverJava('/empty-dir', probe))
            .to.deep.equal({kind: 'invalidJavaHome', path: '/empty-dir'});
        expect(probe.execCalls).to.have.length(0);
    });

    it('skips a JAVA_HOME without bin/java and tries PATH', async function () {
        const installed = {[path.join('/on-path', 'java')]: HOTSPOT_25};
        const probe = probeFor({installed, env: {JAVA_HOME: '/broken', PATH: '/on-path'}});

        expect(await javaRuntime().discoverJava('', probe))
            .to.deep.equal({kind: 'ok', path: path.join('/on-path', 'java'), version: 25});
    });

    it('rejects Java 21 and Java 8 as tooOld, naming the version and the executable', async function () {
        const {discoverJava} = javaRuntime();
        const installed = {[exe('/jdk21')]: JAVA_21, [exe('/jdk8')]: JAVA_8};

        expect(await discoverJava('/jdk21', probeFor({installed})))
            .to.deep.equal({kind: 'tooOld', path: exe('/jdk21'), version: 21});
        expect(await discoverJava('/jdk8', probeFor({installed})))
            .to.deep.equal({kind: 'tooOld', path: exe('/jdk8'), version: 8});
    });

    it('accepts the first Java that has a final FFM API, whatever the VM', async function () {
        const installed = {[exe('/semeru')]: OPENJ9_22};

        expect(await javaRuntime().discoverJava('/semeru', probeFor({installed})))
            .to.deep.equal({kind: 'ok', path: exe('/semeru'), version: 22});
    });

    it('looks for java.exe on Windows', async function () {
        const installed = {[exe('/jdk', 'win32')]: HOTSPOT_25};

        expect(await javaRuntime().discoverJava('/jdk', probeFor({installed, platform: 'win32'})))
            .to.deep.equal({kind: 'ok', path: exe('/jdk', 'win32'), version: 25});
    });
});
