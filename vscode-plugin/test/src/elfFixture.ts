import * as fs from 'fs';

/**
 * ELF files the language-server tests open.
 *
 * `writeLargeSparseElf` produces the same bytes as `LargeSparseElf` in the Kotlin `language-server` tests
 * (layout, offsets and marker), so the host proof and the server tests exercise one file shape.
 * `writeSmallElf` is a few hundred bytes with sections, segments and symbols, for UI checks.
 */

/** Size of the large sparse ELF: 3 GiB plus the section header tail. */
export const LARGE_ELF_SIZE = 3 * 1024 * 1024 * 1024 + 0x1000;

/** Offset of `.text`, and of the marker, in the large sparse ELF: 2.5 GiB. */
export const LARGE_ELF_TEXT_OFFSET = 5 * 512 * 1024 * 1024;

/** The bytes a hex search finds at [LARGE_ELF_TEXT_OFFSET]. */
export const LARGE_ELF_MARKER = Buffer.from('HEXANA-MARKER-2.5GiB', 'latin1');

const SECTION_TABLE_OFFSET = 3 * 1024 * 1024 * 1024;
const NAMES_OFFSET = SECTION_TABLE_OFFSET + 0x100;

interface SectionHeader {
    name: number;
    type: number;
    flags: number;
    address: number;
    offset: number;
    size: number;
    link?: number;
    info?: number;
    addralign?: number;
    entsize?: number;
}

function sectionHeader(section: SectionHeader): Buffer {
    const buffer = Buffer.alloc(64);
    buffer.writeUInt32LE(section.name, 0);
    buffer.writeUInt32LE(section.type, 4);
    buffer.writeBigUInt64LE(BigInt(section.flags), 8);
    buffer.writeBigUInt64LE(BigInt(section.address), 16);
    buffer.writeBigUInt64LE(BigInt(section.offset), 24);
    buffer.writeBigUInt64LE(BigInt(section.size), 32);
    buffer.writeUInt32LE(section.link ?? 0, 40);
    buffer.writeUInt32LE(section.info ?? 0, 44);
    buffer.writeBigUInt64LE(BigInt(section.addralign ?? 1), 48);
    buffer.writeBigUInt64LE(BigInt(section.entsize ?? 0), 56);
    return buffer;
}

interface ElfHeader {
    sectionTableOffset: number;
    programHeaderOffset: number;
    programHeaderCount: number;
    sectionCount: number;
    sectionNameIndex: number;
}

function elfHeader(header: ElfHeader): Buffer {
    const buffer = Buffer.alloc(64);
    Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0]).copy(buffer, 0);
    buffer.writeUInt16LE(2, 0x10); // ET_EXEC
    buffer.writeUInt16LE(0x3e, 0x12); // x86-64
    buffer.writeUInt32LE(1, 0x14);
    buffer.writeBigUInt64LE(0x400000n, 0x18); // entry
    buffer.writeBigUInt64LE(BigInt(header.programHeaderOffset), 0x20);
    buffer.writeBigUInt64LE(BigInt(header.sectionTableOffset), 0x28);
    buffer.writeUInt32LE(0, 0x30);
    buffer.writeUInt16LE(64, 0x34); // ehsize
    buffer.writeUInt16LE(56, 0x36); // phentsize
    buffer.writeUInt16LE(header.programHeaderCount, 0x38);
    buffer.writeUInt16LE(64, 0x3a); // shentsize
    buffer.writeUInt16LE(header.sectionCount, 0x3c);
    buffer.writeUInt16LE(header.sectionNameIndex, 0x3e);
    return buffer;
}

function writeAt(fd: number, position: number, data: Buffer): void {
    fs.writeSync(fd, data, 0, data.length, position);
}

/** Writes the 3 GiB sparse ELF to [file] and returns it. Nothing big hits the disk. */
export function writeLargeSparseElf(file: string): string {
    const names = Buffer.from('\u0000.text\u0000.shstrtab\u0000', 'latin1');
    const fd = fs.openSync(file, 'w');
    try {
        fs.ftruncateSync(fd, LARGE_ELF_SIZE);
        writeAt(fd, 0, elfHeader({
            sectionTableOffset: SECTION_TABLE_OFFSET,
            programHeaderOffset: 0,
            programHeaderCount: 0,
            sectionCount: 3,
            sectionNameIndex: 2,
        }));
        writeAt(fd, LARGE_ELF_TEXT_OFFSET, LARGE_ELF_MARKER);
        writeAt(fd, SECTION_TABLE_OFFSET, Buffer.concat([
            Buffer.alloc(64),
            sectionHeader({
                name: 1, type: 1, flags: 6, address: 0x400000, offset: LARGE_ELF_TEXT_OFFSET, size: LARGE_ELF_MARKER.length,
            }),
            sectionHeader({ name: 7, type: 3, flags: 0, address: 0, offset: NAMES_OFFSET, size: names.length }),
        ]));
        writeAt(fd, NAMES_OFFSET, names);
    } finally {
        fs.closeSync(fd);
    }
    return file;
}

/** Symbols in the ELF of [writeManySymbolsElf]: above the 50,000-row cap of a server-mode table. */
export const MANY_SYMBOLS_COUNT = 60_000;

/** Name of symbol [index] in [writeManySymbolsElf]: `sym_00000` .. `sym_59999`. */
export function manySymbolsName(index: number): string {
    return `sym_${String(index).padStart(5, '0')}`;
}

/**
 * The row-cap fixture generator: an ELF64 with `.text` and a `.symtab` of [count] global functions, so its
 * `Symbols` table has more than 50,000 rows. About 2 MB, written in one piece.
 */
export function writeManySymbolsElf(file: string, count = MANY_SYMBOLS_COUNT): string {
    const text = Buffer.from([0x90, 0x90, 0x90, 0xc3]);
    const strtab = Buffer.concat([
        Buffer.from([0]),
        ...Array.from({ length: count }, (_, i) => Buffer.from(`${manySymbolsName(i)}\u0000`, 'latin1')),
    ]);
    const shstrtab = Buffer.from('\u0000.text\u0000.symtab\u0000.strtab\u0000.shstrtab\u0000', 'latin1');
    const symtab = Buffer.alloc((count + 1) * 24);
    const nameLength = manySymbolsName(0).length + 1;
    for (let i = 0; i < count; i++) {
        const at = (i + 1) * 24;
        symtab.writeUInt32LE(1 + i * nameLength, at);
        symtab.writeUInt8(0x12, at + 4); // GLOBAL FUNC
        symtab.writeUInt16LE(1, at + 6); // .text
        symtab.writeBigUInt64LE(BigInt(0x400040), at + 8);
        symtab.writeBigUInt64LE(BigInt(text.length), at + 16);
    }

    const textOffset = 0x40;
    const shstrtabOffset = textOffset + text.length;
    const strtabOffset = align8(shstrtabOffset + shstrtab.length);
    const symtabOffset = align8(strtabOffset + strtab.length);
    const sectionTableOffset = align8(symtabOffset + symtab.length);
    const image = Buffer.alloc(sectionTableOffset + 5 * 64);
    elfHeader({
        sectionTableOffset, programHeaderOffset: 0, programHeaderCount: 0, sectionCount: 5, sectionNameIndex: 4,
    }).copy(image, 0);
    text.copy(image, textOffset);
    shstrtab.copy(image, shstrtabOffset);
    strtab.copy(image, strtabOffset);
    symtab.copy(image, symtabOffset);
    Buffer.concat([
        Buffer.alloc(64),
        sectionHeader({ name: 1, type: 1, flags: 6, address: 0x400040, offset: textOffset, size: text.length }),
        sectionHeader({
            name: 7, type: 2, flags: 0, address: 0, offset: symtabOffset, size: symtab.length,
            link: 3, info: 1, addralign: 8, entsize: 24,
        }),
        sectionHeader({ name: 15, type: 3, flags: 0, address: 0, offset: strtabOffset, size: strtab.length }),
        sectionHeader({ name: 23, type: 3, flags: 0, address: 0, offset: shstrtabOffset, size: shstrtab.length }),
    ]).copy(image, sectionTableOffset);
    fs.writeFileSync(file, image);
    return file;
}

function align8(value: number): number {
    return (value + 7) & ~7;
}

/** Name of the symbols in the small ELF's `.symtab`, for tests that look for them in a table. */
export const SMALL_ELF_SYMBOLS = ['main', 'helper'];

/** Writes a 584-byte ELF64 with a segment, `.text`, `.symtab` (`main`, `helper`) and string tables. */
export function writeSmallElf(file: string): string {
    const text = Buffer.from([0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0x90, 0xc3]);
    const strtab = Buffer.from('\u0000main\u0000helper\u0000', 'latin1');
    const shstrtab = Buffer.from('\u0000.text\u0000.symtab\u0000.strtab\u0000.shstrtab\u0000', 'latin1');
    const symtab = Buffer.alloc(3 * 24);
    const symbols: Array<{ name: number }> = [{ name: 1 }, { name: 6 }];
    symbols.forEach((symbol, index) => {
        const at = (index + 1) * 24;
        symtab.writeUInt32LE(symbol.name, at);
        symtab.writeUInt8(0x12, at + 4); // GLOBAL FUNC
        symtab.writeUInt16LE(1, at + 6); // .text
        symtab.writeBigUInt64LE(BigInt(0x400078), at + 8);
        symtab.writeBigUInt64LE(BigInt(text.length), at + 16);
    });

    const textOffset = 0x78;
    const strtabOffset = 0x88;
    const symtabOffset = 0x98;
    const shstrtabOffset = 0xe0;
    const sectionTableOffset = 0x108;
    const total = sectionTableOffset + 5 * 64;

    const program = Buffer.alloc(56);
    program.writeUInt32LE(1, 0); // PT_LOAD
    program.writeUInt32LE(5, 4); // R+X
    program.writeBigUInt64LE(0n, 8);
    program.writeBigUInt64LE(0x400000n, 16);
    program.writeBigUInt64LE(0x400000n, 24);
    program.writeBigUInt64LE(BigInt(total), 32);
    program.writeBigUInt64LE(BigInt(total), 40);
    program.writeBigUInt64LE(0x1000n, 48);

    const image = Buffer.alloc(total);
    elfHeader({
        sectionTableOffset, programHeaderOffset: 64, programHeaderCount: 1, sectionCount: 5, sectionNameIndex: 4,
    }).copy(image, 0);
    program.copy(image, 64);
    text.copy(image, textOffset);
    strtab.copy(image, strtabOffset);
    symtab.copy(image, symtabOffset);
    shstrtab.copy(image, shstrtabOffset);
    const sections = [
        Buffer.alloc(64),
        sectionHeader({ name: 1, type: 1, flags: 6, address: 0x400078, offset: textOffset, size: text.length }),
        sectionHeader({
            name: 7, type: 2, flags: 0, address: 0, offset: symtabOffset, size: symtab.length,
            link: 3, info: 1, addralign: 8, entsize: 24,
        }),
        sectionHeader({ name: 15, type: 3, flags: 0, address: 0, offset: strtabOffset, size: strtab.length }),
        sectionHeader({ name: 23, type: 3, flags: 0, address: 0, offset: shstrtabOffset, size: shstrtab.length }),
    ];
    Buffer.concat(sections).copy(image, sectionTableOffset);
    fs.writeFileSync(file, image);
    return file;
}
