package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Hand-written test bytes: every argument is one byte (0..255). */
internal fun bytes(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }

/** Bytes of a length-prefixed UTF-8 string (`len:<u32> bytes`), single-byte length only. */
internal fun str(s: String): IntArray {
    val encoded = s.encodeToByteArray()
    require(encoded.size < 0x80)
    return intArrayOf(encoded.size) + IntArray(encoded.size) { encoded[it].toInt() and 0xff }
}

internal fun bytesOf(vararg parts: Any): ByteArray {
    val out = mutableListOf<Int>()
    for (p in parts) {
        when (p) {
            is Int -> out.add(p)
            is IntArray -> out.addAll(p.toList())
            is String -> out.addAll(str(p).toList())
            else -> error("unsupported part $p")
        }
    }
    return ByteArray(out.size) { out[it].toByte() }
}

internal fun ByteArray.buffer(): CommonByteBuffer = toCommonByteBuffer()

/** Section objects whose content is the whole of [content] (content offset 0). */
internal fun typesSection(content: ByteArray) = WasmComponentTypesSection(content.size, 0, content.size, 0)
internal fun importSection(content: ByteArray) = WasmComponentImportSection(content.size, 0, content.size, 0)
internal fun exportSection(content: ByteArray) = WasmComponentExportSection(content.size, 0, content.size, 0)
internal fun instanceSection(content: ByteArray) = WasmInstanceSection(content.size, 0, content.size, 0)
internal fun coreInstanceSection(content: ByteArray) = WasmCoreInstanceSection(content.size, 0, content.size, 0)
internal fun coreTypeSection(content: ByteArray) = WasmComponentCoreTypeSection(content.size, 0, content.size, 0)
internal fun canonSection(content: ByteArray) = WasmCanonSection(content.size, 0, content.size, 0)

internal fun assertPrimitive(expected: ComponentPrimitiveType, actual: Any?) {
    val value = assertIs<ComponentPrimitiveValueType>(actual)
    assertEquals(expected, value.type)
}

internal fun assertTypeIdx(expected: UInt, actual: Any?) {
    val value = assertIs<ComponentValueIdxType>(actual)
    assertEquals(expected, value.idx)
}

/**
 * Expected case of a variant: `null` = no payload type, `Int` = type index,
 * `ComponentPrimitiveType` = primitive payload.
 */
internal fun assertCase(label: String, expectedType: Any?, actual: CaseLabelValueType) {
    assertEquals(label, actual.label)
    when (expectedType) {
        null -> assertNull(actual.value, "case $label must have no payload")
        is Int -> assertTypeIdx(expectedType.toUInt(), actual.value)
        is ComponentPrimitiveType -> assertPrimitive(expectedType, actual.value)
        else -> error("bad expectation $expectedType")
    }
}
