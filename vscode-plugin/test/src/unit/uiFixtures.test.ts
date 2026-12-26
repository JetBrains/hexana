import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import {expect} from 'chai';
import {MANY_SYMBOLS_COUNT, manySymbolsName, writeManySymbolsElf} from '../elfFixture';
import {
    codeSectionOffset,
    coreWasmBytes,
    TRUNCATED_WASM_CUT_PAST_CODE_SECTION,
    unknownFormatBytes,
    writeTruncatedWasm,
} from '../wasmFixture';

/** The generated files the language-server UI checks open are what those checks assume. */
describe('language server UI fixtures', function () {
    let dir: string;

    beforeEach(function () {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hexana-ui-fixtures-'));
    });

    afterEach(function () {
        fs.rmSync(dir, {recursive: true, force: true});
    });

    it('the core Wasm module has its sections in order and a code section last', function () {
        const bytes = coreWasmBytes();
        expect(Array.from(bytes.subarray(0, 8))).to.deep.equal([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]);
        const code = codeSectionOffset(bytes);
        expect(code + 2 + bytes[code + 1], 'the code section ends the module').to.equal(bytes.length);
    });

    it('the truncated Wasm is cut inside the code section, at its pinned offset', function () {
        const full = coreWasmBytes();
        const file = writeTruncatedWasm(path.join(dir, 'cut.wasm'));
        const cut = fs.readFileSync(file);
        const code = codeSectionOffset(full);

        expect(cut.length).to.equal(code + TRUNCATED_WASM_CUT_PAST_CODE_SECTION);
        expect(cut.length, 'past the code section header').to.be.greaterThan(code + 2);
        expect(cut.length, 'before the end of the code section').to.be.lessThan(full.length);
        expect(cut.equals(full.subarray(0, cut.length))).to.equal(true);
    });

    it('the unknown-format bytes start with no known magic and are deterministic', function () {
        const bytes = unknownFormatBytes();
        expect(bytes.subarray(0, 4).toString('latin1')).to.not.be.oneOf(['\u0000asm', '\u007fELF', 'PK\u0003\u0004']);
        expect(bytes.subarray(0, 2).toString('latin1')).to.not.equal('MZ');
        expect(unknownFormatBytes().equals(bytes)).to.equal(true);
    });

    it('the row-cap ELF has more than 50,000 named symbols', function () {
        const file = writeManySymbolsElf(path.join(dir, 'many.elf'));
        const image = fs.readFileSync(file);
        expect(MANY_SYMBOLS_COUNT).to.be.greaterThan(50_000);

        const sectionTable = Number(image.readBigUInt64LE(0x28));
        const symtab = sectionTable + 2 * 64;
        expect(image.readUInt32LE(symtab + 4), 'SHT_SYMTAB').to.equal(2);
        expect(Number(image.readBigUInt64LE(symtab + 32)) / 24, 'entries, with the null symbol').to.equal(MANY_SYMBOLS_COUNT + 1);
        expect(image.includes(Buffer.from(`${manySymbolsName(MANY_SYMBOLS_COUNT - 1)}\u0000`, 'latin1'))).to.equal(true);
    });
});
