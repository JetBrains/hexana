package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.components.ComponentCoreInstance.componentSortWithIndex
import org.jetbrains.hexana.wasm.components.ComponentExportSection.exportRecord
import org.jetbrains.hexana.wasm.sections.WasmSection
import org.jetbrains.hexana.wasm.sections.WasmSectionUnresolved
import org.jetbrains.hexana.wasm.sections.consumeArray
import org.jetbrains.hexana.wasm.sections.consumeString
import org.jetbrains.hexana.wasm.sections.consumeArrayPartial

class WasmComponentExportSection(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int): WasmSection("ComponentExport", sectionSize,
    sectionOffset,
    contentSize,
    contentOffset
) {
    companion object {
        const val SECTION_ID: Byte = 11
    }
    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    fun CommonByteBuffer.scan(): List<WasmComponentExport> {
        position(contentOffset)
        val list = mutableListOf<WasmComponentExport>()
        consumeArray(contentOffset + contentSize) {
            list.add(exportRecord())
        }
        return list
    }

    /** Returns the decoded export prefix and the first unreadable entry offset. */
    fun CommonByteBuffer.scanPartial(): Pair<List<WasmComponentExport>, Int?> = run {
        position(contentOffset)
        consumeArrayPartial(contentOffset + contentSize) { exportRecord() }.let { it.values to it.failureOffset }
    }
}

object ComponentExportSection {
    fun CommonByteBuffer.exportRecord(): WasmComponentExport {
        val offset = position()
        val name = componentExternName()
        val sortIndex = componentSortWithIndex()
        val externDescription = readOptional("export extern type") { externDescription() }
        return WasmComponentExport(
            offset, position() - offset, name.name, name.versionSuffix, sortIndex, externDescription,
            name.implements, name.externalId,
        )
    }
}

/** A component `export`; [version], [implements] and [externalId] are the `nameattributes` 0x02 attributes. */
class WasmComponentExport(
    val offset: Int,
    val size: Int,
    val exportName: String,
    val version: String?,
    val sortIndex: ComponentSortIndex,
    val externDescription: ComponentExternDescription? = null,
    val implements: String? = null,
    val externalId: String? = null,
)
