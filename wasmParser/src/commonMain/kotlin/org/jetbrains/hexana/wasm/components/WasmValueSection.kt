package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmSection
import org.jetbrains.hexana.wasm.sections.WasmSectionUnresolved
import org.jetbrains.hexana.wasm.sections.consumeArrayPartial
import org.jetbrains.hexana.wasm.sections.consumeUnsignedInt

/** Component value section (`section_12(vec(<value>))`) 🪙. */
class WasmValueSection(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int): WasmSection("Value", sectionSize,
    sectionOffset,
    contentSize,
    contentOffset
) {
    companion object {
        const val SECTION_ID: Byte = 12
    }
    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    /** Returns the decoded value prefix and the offset of the first entry that could not be decoded. */
    fun CommonByteBuffer.scanValuesPartial(): Pair<List<ComponentValueDef>, Int?> = run {
        val end = contentOffset + contentSize
        position(contentOffset)
        consumeArrayPartial(end) {
            val offset = position()
            val type = componentValueType()
            val lenOffset = position()
            val len = consumeUnsignedInt()
            val payloadOffset = position()
            if (len > end - payloadOffset) {
                throw WasmParseException("Value payload length $len at offset 0x${lenOffset.toString(16)} exceeds the section")
            }
            position(payloadOffset + len)
            ComponentValueDef(offset, position() - offset, type, payloadOffset, len)
        }.let { it.values to it.failureOffset }
    }

    /** Returns the decoded value prefix; never throws. */
    fun CommonByteBuffer.scanValues(): List<ComponentValueDef> = scanValuesPartial().first
}

/**
 * `value ::= t:<valtype> len:<core:u32> v:<val(t)>`. The payload `val(t)` is not decoded; it is kept as the
 * byte range [payloadOffset]/[payloadSize]. [offset]/[size] cover the whole entry.
 */
class ComponentValueDef(
    val offset: Int,
    val size: Int,
    val type: ComponentValueType,
    val payloadOffset: Int,
    val payloadSize: Int,
)
