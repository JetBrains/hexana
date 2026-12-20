import * as fs from 'fs';

/**
 * Core Wasm files the language-server UI tests open.
 *
 * `writeCoreWasm` builds a small module with a type, an import (`env.log`), two functions, two exports (`add`,
 * `main`) and a code section, so the probed tabs `Imports`, `Exports` and `Functions` exist and have rows.
 * `writeTruncatedWasm` cuts that module inside its code section, for the truncated-module state.
 */

/** Section id of the code section. */
const CODE_SECTION_ID = 10;

/** The bytes past the code section's id byte at which [writeTruncatedWasm] cuts: inside the second body. */
export const TRUNCATED_WASM_CUT_PAST_CODE_SECTION = 16;

function name(text: string): number[] {
    const bytes = Array.from(Buffer.from(text, 'utf8'));
    return [bytes.length, ...bytes];
}

function section(id: number, content: number[]): number[] {
    if (content.length > 0x7f) {
        throw new Error('the fixture keeps every section below 128 bytes (one-byte LEB128 size)');
    }
    return [id, content.length, ...content];
}

/** The module bytes. Export names are what the UI checks look for in the `Exports` rows. */
export const CORE_WASM_EXPORTS = ['add', 'main'];
export const CORE_WASM_IMPORTS = ['log'];

export function coreWasmBytes(): Buffer {
    const addBody = [0x00, 0x20, 0x00, 0x20, 0x01, 0x6a, 0x0b]; // local.get 0, local.get 1, i32.add, end
    const mainBody = [0x00, ...new Array<number>(40).fill(0x01), 0x10, 0x00, 0x0b]; // 40 x nop, call 0, end
    const bytes = [
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
        // type: (i32, i32) -> i32 and () -> ()
        ...section(1, [0x02, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, 0x60, 0x00, 0x00]),
        // import: env.log, func of type 1
        ...section(2, [0x01, ...name('env'), ...name('log'), 0x00, 0x01]),
        // function: add (type 0), main (type 1)
        ...section(3, [0x02, 0x00, 0x01]),
        // export: add = func 1, main = func 2 (func 0 is the import)
        ...section(7, [0x02, ...name('add'), 0x00, 0x01, ...name('main'), 0x00, 0x02]),
        ...section(CODE_SECTION_ID, [0x02, addBody.length, ...addBody, mainBody.length, ...mainBody]),
    ];
    return Buffer.from(bytes);
}

/** Offset of the code section's id byte in [bytes] (walks the section headers; every size is one LEB128 byte here). */
export function codeSectionOffset(bytes: Buffer): number {
    let at = 8;
    while (at < bytes.length) {
        if (bytes[at] === CODE_SECTION_ID) {
            return at;
        }
        at += 2 + bytes[at + 1];
    }
    throw new Error('no code section');
}

export function writeCoreWasm(file: string): string {
    fs.writeFileSync(file, coreWasmBytes());
    return file;
}

/**
 * The core module cut at `code section offset + 16`, which is inside the `main` body. The same cut rule as the
 * server's truncated Wasm fixture (`StructureFailureTest`), which pins the outcome the server gives for it.
 */
export function writeTruncatedWasm(file: string): string {
    const bytes = coreWasmBytes();
    const cut = codeSectionOffset(bytes) + TRUNCATED_WASM_CUT_PAST_CODE_SECTION;
    if (cut >= bytes.length) {
        throw new Error(`the cut at ${cut} is not inside the code section (module is ${bytes.length} bytes)`);
    }
    fs.writeFileSync(file, bytes.subarray(0, cut));
    return file;
}

/** [size] deterministic pseudo-random bytes with no known magic (the first byte is never a format's first byte). */
export function unknownFormatBytes(size = 4096): Buffer {
    const bytes = Buffer.alloc(size);
    let state = 0x2545f491;
    for (let i = 0; i < size; i++) {
        state ^= state << 13;
        state ^= state >>> 17;
        state ^= state << 5;
        bytes[i] = state & 0xff;
    }
    bytes[0] = 0xa5;
    bytes[1] = 0x5a;
    return bytes;
}
