import {expect} from 'chai';
import {eligibility, UriLike} from './languageServerKit';

function uri(scheme: string, fsPath: string, query = ''): UriLike {
    return {scheme, fsPath, path: fsPath, query, toString: () => `${scheme}:${fsPath}${query ? '?' + query : ''}`};
}

/**
 * The server path is for local files only. Everything else keeps the current open path unchanged, and nothing about
 * it counts as a failure: no warning, no badge.
 */
describe('language server eligibility', function () {
    const eligible = (enabled: boolean, target: UriLike): boolean =>
        eligibility().isLanguageServerEligible({enabled, uri: target});

    it('serves a local file when the setting is on', function () {
        expect(eligible(true, uri('file', '/work/app.elf'))).to.equal(true);
        expect(eligible(true, uri('file', '/work/module.wasm'))).to.equal(true);
        expect(eligible(true, uri('file', '/work/no-extension'))).to.equal(true);
        expect(eligible(true, uri('file', 'C:\\work\\app.exe'))).to.equal(true);
    });

    it('never serves anything with the setting off', function () {
        expect(eligible(false, uri('file', '/work/app.elf'))).to.equal(false);
        expect(eligible(false, uri('file', '/work/module.wasm'))).to.equal(false);
    });

    it('leaves gzip to the current path, by file name', function () {
        expect(eligible(true, uri('file', '/work/module.wasm.gz'))).to.equal(false);
        expect(eligible(true, uri('file', '/work/bundle.tgz'))).to.equal(false);
        expect(eligible(true, uri('file', '/work/bundle.tar.gz'))).to.equal(false);
        expect(eligible(true, uri('file', '/work/UPPER.TAR.GZ'))).to.equal(false);
    });

    it('leaves nested modules, archive entries, diffs and in-memory documents to the current path', function () {
        expect(eligible(true, uri('hexana-module', '/child.wasm', 'parent=file%3A%2Fa.zip&entry=child.wasm'))).to.equal(false);
        expect(eligible(true, uri('hexana-module', '/a ↔ b', 'diff=true&mode=hex&left=x&right=y'))).to.equal(false);
        expect(eligible(true, uri('hexana-module', '/http-body.bin', 'source=http-body'))).to.equal(false);
    });

    it('leaves non-file schemes to the current path', function () {
        expect(eligible(true, uri('vscode-remote', '/work/app.elf'))).to.equal(false);
        expect(eligible(true, uri('untitled', 'Untitled-1'))).to.equal(false);
        expect(eligible(true, uri('git', '/work/app.elf'))).to.equal(false);
        expect(eligible(true, uri('vscode-vfs', '/repo/app.elf'))).to.equal(false);
    });
});
