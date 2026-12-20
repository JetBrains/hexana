package org.jetbrains.hexana.providers.format

import org.jetbrains.hexana.document.binaryDocumentOf
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.document.io.toCommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmBinaryProvider
import org.jetbrains.hexana.wasm.WasmModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.opcodes.OpCode
import kotlin.test.assertIs

/** Opcodes of defined function [definedIndex] of [bytes], decoded by wasmParser. */
internal fun memory64FunctionOps(bytes: ByteArray, definedIndex: Int = 0): List<OpCode> {
    val buffer = bytes.toCommonByteBuffer()
    val result = WasmParser().parse(buffer)
    assertIs<WasmParseSuccess>(result)
    val module = assertIs<WasmModule>(result.wasmModule)
    return with(module.codeSection!!) { buffer.scan() }[definedIndex].opCodes
}

internal fun memory64Parsed(bytes: ByteArray): WasmParsedBinary {
    val snapshot = binaryDocumentOf(bytes.toCommonByteBuffer()).snapshot()
    val provider = WasmBinaryProvider(snapshot.toCommonByteBuffer())
    return WasmParsedBinary.fromProvider(provider, snapshot)
}

/** Every element chunk of the WAT chunk tree, in tree order. */
internal fun memory64Elements(parsed: WasmParsedBinary): List<BinaryChunk.Element> {
    val tree = buildWasmChunkTree(parsed)
    return (0 until tree.totalChunks).map { tree.chunkAt(it) }.filterIsInstance<BinaryChunk.Element>()
}

/** All rows of every element chunk of [kind] (e.g. [WasmSectionKinds.CODE]). */
internal fun memory64Rows(parsed: WasmParsedBinary, kind: Any? = null): List<RenderedRow> {
    val renderer = WasmHexanaWatRenderer(parsed)
    return memory64Elements(parsed)
        .filter { kind == null || it.kind == kind }
        .flatMap { renderer.renderRows(parsed.snapshot, it) }
}

internal fun RenderedRow.text(): String = tokens.joinToString("") { it.text }
