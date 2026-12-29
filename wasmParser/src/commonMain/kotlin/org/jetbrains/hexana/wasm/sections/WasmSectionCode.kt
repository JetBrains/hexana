package org.jetbrains.hexana.wasm.sections

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.WasmRange
import org.jetbrains.hexana.wasm.WasmNamedRange
import org.jetbrains.hexana.wasm.opcodes.OpCode
import org.jetbrains.hexana.wasm.opcodes.OpCodeWithValue
import org.jetbrains.hexana.wasm.opcodes.parseOpCodes
import org.jetbrains.hexana.wasm.sections.StandardTypesParser.valueType

class WasmSectionCode(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int) :
    WasmSection("Code", sectionSize, sectionOffset, contentSize, contentOffset) {

    companion object {
        const val SECTION_ID: Byte = 10
    }

    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    override fun getRecordRanges(buffer: CommonByteBuffer): List<WasmNamedRange> {
        return with (buffer) {
            scan().mapIndexed { index, record ->
                WasmNamedRange(record, "func $index")
            }
        }
    }

    fun CommonByteBuffer.scan(): List<WasmCodeRecord> {
        // https://webassembly.github.io/spec/core/binary/modules.html#binary-codesec
        this.position(contentOffset)

        val wasmCodeRecords = mutableListOf<WasmCodeRecord>()

        consumeArray { funcIndx ->
            wasmCodeRecords.add(consumeCodeEntry())
        }

        return wasmCodeRecords
    }

    /**
     * Builds a lightweight index of code entry byte offsets without parsing opcodes.
     * Each entry records the start position of the code entry in the buffer.
     * Use [CommonByteBuffer.parseCodeEntry] to parse a single entry by its offset.
     */
    fun CommonByteBuffer.scanOffsets(): List<CodeEntryOffset> {
        position(contentOffset)
        val count = getULEB128().toInt()
        val offsets = ArrayList<CodeEntryOffset>(count)
        repeat(count) {
            val entryStart = position()
            val funSize = getULEB128().toUInt()
            val bodyStart = position()
            position(bodyStart + funSize.toInt())
            offsets.add(CodeEntryOffset(entryStart, sizeFromOffset(entryStart)))
        }
        return offsets
    }

    fun CommonByteBuffer.scanCodeEntries(declaredFuncIdxs: List<Int>): Map<Int, WasmCodeRecord> {
        val wasmCodeRecords = mutableMapOf<Int, WasmCodeRecord>()
        position(contentOffset)
        consumeArray { idx ->
            val current = position()
            val funSize = getULEB128().toUInt()
            if (idx in declaredFuncIdxs) {
                position(current) // code entry reread funcSize.
                wasmCodeRecords[idx] = consumeCodeEntry()
            } else {
                position(position() + funSize.toInt())
            }
        }
        return wasmCodeRecords
    }

    fun CommonByteBuffer.scanOpcodesForIndices(declaredFuncIdxs: List<Int>): Map<Int, List<OpCode>> {
        return scanCodeEntries(declaredFuncIdxs).map { it.key to it.value.opCodes }.toMap()
    }

    fun CommonByteBuffer.scanLocalsEntries(declaredFuncIdxs: List<Int>): Map<Int, List<WasmCodeLocalRecord>> {
        return scanCodeEntries(declaredFuncIdxs).map { it.key to it.value.locals }.toMap()
    }
}

fun CommonByteBuffer.consumeCodeEntry(): WasmCodeRecord {
    val codeEntryStart = position()
    val locals = mutableListOf<WasmCodeLocalRecord>()
    try {
        val funSize = getULEB128().toUInt()
        val bodyStart = position()
        try {
            consumeLocals(locals)
            val opCodes = parseOpCodes(bodyStart + funSize.toInt())
            val fullSize = (bodyStart - codeEntryStart) + funSize.toInt()
            return WasmCodeRecord(codeEntryStart, fullSize, locals, opCodes).also {
                position(codeEntryStart + fullSize)
            }
        } catch (e: Exception) {
            position(bodyStart)
            val bytesToRead = minOf(funSize.toInt(), remaining())
            val raw = MemoryRegion(bodyStart, bytesToRead)
            position(bodyStart + bytesToRead)
            return WasmCodeRecord(
                codeEntryStart,
                sizeFromOffset(codeEntryStart),
                locals,
                listOf(UnparsedOpCode(e, raw, codeEntryStart))
            )
        }
    } catch (e: Exception) {
        val raw = MemoryRegion(codeEntryStart, remaining())
        return WasmCodeRecord(
            codeEntryStart,
            remaining(),
            locals,
            listOf(UnparsedOpCode(e, raw, codeEntryStart))
        )
    }
}

fun CommonByteBuffer.consumeLocals(locals: MutableList<WasmCodeLocalRecord>) {
    consumeArray { localIndex ->
        val local = getULEB128().toInt()
        val type = valueType() ?: throw WasmParseException("unrecognized local value type at offset ${position() - 1}")
        locals.add(WasmCodeLocalRecord(local, type))
    }
}

data class MemoryRegion(val offset: Int, val size: Int)
class UnparsedOpCode(val e: Throwable, rawCodes: MemoryRegion, offset: Int = 0): OpCodeWithValue<MemoryRegion>(rawCodes, offset)

/** Lightweight index entry: byte offset and size of a code entry, without parsed opcodes. */
data class CodeEntryOffset(val offset: Int, val size: Int)

/** Parse a single code entry at the given byte offset. */
fun CommonByteBuffer.parseCodeEntry(entryOffset: Int): WasmCodeRecord {
    position(entryOffset)
    return consumeCodeEntry()
}

/**
 * Position of the first instruction of the code entry that starts at [entryOffset], that is, behind the entry's
 * size and its local declarations. Moves the position of this buffer, so pass a duplicate of a shared one.
 */
fun CommonByteBuffer.codeEntryOpcodesStart(entryOffset: Int): Int {
    position(entryOffset)
    getULEB128() // size of the entry
    consumeLocals(mutableListOf())
    return position()
}

data class WasmCodeLocalRecord(val local: Int, val type: WasmValueType<*>)
data class WasmCodeRecord(
    override val offset: Int,
    override val size: Int,
    val locals: List<WasmCodeLocalRecord>,
    val opCodes: List<OpCode>,
) : WasmRange