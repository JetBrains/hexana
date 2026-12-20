package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.boundedDuplicate
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmSection
import org.jetbrains.hexana.wasm.sections.WasmSectionUnresolved
import org.jetbrains.hexana.wasm.sections.consumeArray
import org.jetbrains.hexana.wasm.sections.consumeUnsignedUInt

/** Component start section (`section_9(<start>)`) 🪙. */
class WasmComponentStartSection(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int): WasmSection("Start", sectionSize,
    sectionOffset,
    contentSize,
    contentOffset
) {
    companion object {
        const val SECTION_ID: Byte = 9
    }
    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    /** Decodes the start function; `null` when it cannot be decoded. Never throws. */
    fun CommonByteBuffer.parseStart(): ComponentStart? = parseStartPartial().first

    /** Decodes the start function, or returns `null` paired with the content offset when it cannot be decoded. */
    fun CommonByteBuffer.parseStartPartial(): Pair<ComponentStart?, Int?> {
        val end = contentOffset + contentSize
        if (contentOffset < 0 || end > limit()) return null to contentOffset
        return try {
            position(contentOffset)
            val view = boundedDuplicate(end)
            val funcIndex = view.consumeUnsignedUInt()
            val args = mutableListOf<UInt>()
            view.consumeArray(end) { args += consumeUnsignedUInt() }
            val resultCount = view.consumeUnsignedUInt()
            if (view.position() != end) {
                throw WasmParseException("Start section has ${end - view.position()} trailing bytes")
            }
            ComponentStart(contentOffset, contentSize, funcIndex, args, resultCount) to null
        } catch (_: Exception) {
            null to contentOffset
        }
    }
}

/**
 * `start ::= f:<funcidx> arg*:vec(<valueidx>) r:<u32>`. [offset]/[size] cover the section content.
 */
class ComponentStart(
    val offset: Int,
    val size: Int,
    val funcIndex: UInt,
    val args: List<UInt>,
    val resultCount: UInt,
)
