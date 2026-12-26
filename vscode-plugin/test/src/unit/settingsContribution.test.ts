import * as fs from 'fs';
import * as path from 'path';
import {expect} from 'chai';

interface SettingSchema {
    type?: string;
    default?: unknown;
    scope?: string;
    tags?: string[];
    description?: string;
    markdownDescription?: string;
}

interface Manifest {
    dependencies?: Record<string, string>;
    contributes: {
        configuration: { properties: Record<string, SettingSchema> };
        commands: Array<{ command: string; title: string }>;
        menus?: { commandPalette?: Array<{ command: string; when?: string }> };
    };
}

/** `vscode-plugin/package.json`: the first manifest above here that is the Hexana extension. */
function manifest(): Manifest {
    for (let dir = __dirname; ; dir = path.dirname(dir)) {
        const candidate = path.join(dir, 'package.json');
        if (fs.existsSync(candidate)) {
            const parsed = JSON.parse(fs.readFileSync(candidate, 'utf8'));
            if (parsed.name === 'hexana-wasm') {
                return parsed as Manifest;
            }
        }
        if (path.dirname(dir) === dir) {
            throw new Error('the hexana-wasm package.json was not found above ' + __dirname);
        }
    }
}

/**
 * The manifest side of the opt-in language server: where each setting may be set, and when the restart command
 * is offered. The scopes are the point: `javaHome` names an executable the extension runs, so it is `machine`
 * (user and remote settings, never a workspace), and the switch itself is per window.
 */
describe('language server settings and command contribution', function () {
    it('declares hexana.languageServer.enabled: off by default, per window, experimental and preview', function () {
        const setting = manifest().contributes.configuration.properties['hexana.languageServer.enabled'];

        expect(setting, 'hexana.languageServer.enabled is not contributed').to.not.equal(undefined);
        expect(setting.type).to.equal('boolean');
        expect(setting.default).to.equal(false);
        expect(setting.scope).to.equal('window');
        expect(setting.tags).to.have.members(['experimental', 'preview']);
        // `include`, not `equal`: the Windows lock sentence (next test) is appended; its exact copy is not pinned.
        expect(setting.markdownDescription).to.include(
            'Parse local files in the Hexana language server (requires Java 22 or later) instead of in the editor. ' +
            'The server memory-maps the file, so files larger than 2 GB open without loading them.',
        );
        // The limits of the mode, by their facts; the rest of the copy is free to change.
        for (const fact of [
            'read-only', 'WAT', 'Run, Debug and scripts', 'do not expand', '50,000 rows', 'file_associations.json',
            'SSL key logs', 'Applies to files opened after the change.', 'DWARF', 'Compatibility',
            'nested modules and archive entries', 'companion PDB files', 'symbol maps',
        ]) {
            expect(setting.markdownDescription).to.include(fact);
        }
    });

    it('says that on Windows the file is locked while the user interacts with it', function () {
        // A rebuild that fails on Windows must be traceable to Hexana from the setting itself.
        const setting = manifest().contributes.configuration.properties['hexana.languageServer.enabled'];
        const text = setting.markdownDescription ?? setting.description ?? '';

        expect(text).to.match(/Windows/);
        expect(text).to.match(/lock/i);
    });

    it('declares hexana.languageServer.javaHome as a machine-scoped string, empty by default', function () {
        const setting = manifest().contributes.configuration.properties['hexana.languageServer.javaHome'];

        expect(setting, 'hexana.languageServer.javaHome is not contributed').to.not.equal(undefined);
        expect(setting.type).to.equal('string');
        expect(setting.default).to.equal('');
        expect(setting.scope).to.equal('machine');
        expect(setting.description).to.equal(
            'Path to a Java 22 or later home used by the Hexana language server on this machine. In a remote ' +
            'window, set it in the Remote settings. Leave empty to use JAVA_HOME or java on PATH.',
        );
    });

    it('contributes the restart command, offered in the palette only while the setting is on', function () {
        const {commands, menus} = manifest().contributes;

        const command = commands.find((entry) => entry.command === 'hexana.languageServer.restart');
        expect(command, 'hexana.languageServer.restart is not contributed').to.not.equal(undefined);
        expect(command!.title).to.equal('Hexana: Restart Language Server');

        const palette = menus?.commandPalette?.find((entry) => entry.command === 'hexana.languageServer.restart');
        expect(palette, 'no commandPalette entry for the restart command').to.not.equal(undefined);
        expect(palette!.when).to.equal('config.hexana.languageServer.enabled');
    });

    it('ships the LSP client library the host starts the server with', function () {
        expect(manifest().dependencies?.['vscode-languageclient']).to.match(/^\^?9\./);
    });
});
