package org.jetbrains.hexana

import com.intellij.util.indexing.*
import com.intellij.util.io.EnumeratorStringDescriptor
import org.jetbrains.hexana.dwarf.DwarfLineUnitHeader
import org.jetbrains.hexana.dwarf.LineNumberFileEntryV4
import org.jetbrains.hexana.dwarf.dwarf5FilePath
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.wasm.BaseModule
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor

val DwarfIndexId: ID<String, Void?> = ID.create("DwarfIndex")

class DwarfIndex : ScalarIndexExtension<String>() {
    override fun getName() = DwarfIndexId

    override fun getInputFilter() = FileBasedIndex.InputFilter { it.fileType == WasmFileType.INSTANCE }

    override fun dependsOnFileContent() = true

    override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE

    override fun getVersion(): Int = 2

    override fun getIndexer() = DataIndexer<String, Void?, FileContent> { content ->
        try {
            val buffer = content.content.toCommonByteBuffer()
            val parseResult = WasmParser().parse(buffer) as? WasmParseSuccess ?: return@DataIndexer emptyMap()
            val module = parseResult.wasmModule as? BaseModule ?: return@DataIndexer emptyMap()
            val accessor = WasmDwarfAccessor(module)
            val lineSection = accessor.debugLineSection() ?: return@DataIndexer emptyMap()
            val headers = with(lineSection) { buffer.scanLineTable() }
            val result = mutableMapOf<String, Void?>()
            for (header in headers) {
                for (fileName in buffer.extractFileNames(header)) {
                    result[fileName] = null
                }
            }
            result
        } catch (_: Exception) {
            // Silently ignore malformed DWARF data during indexing
            emptyMap()
        }
    }
}

internal fun CommonByteBuffer.extractFileNames(header: DwarfLineUnitHeader<*>): List<String> {
    return when (header) {
        is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V4 ->
            resolveV4FileNames(header.includeDirectories, header.includeFiles)

        is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V4 ->
            resolveV4FileNames(header.includeDirectories, header.includeFiles)

        is DwarfLineUnitHeader.Dwarf32LineUnitHeader.V5 ->
            header.fileNames.indices.mapNotNull { dwarf5FilePath(header, it) }

        is DwarfLineUnitHeader.Dwarf64LineUnitHeader.V5 ->
            emptyList()
    }
}

private fun resolveV4FileNames(
    includeDirectories: List<String>,
    includeFiles: List<LineNumberFileEntryV4>
): List<String> {
    return includeFiles.map { fileEntry ->
        val directory = when (val dirIndex = fileEntry.dirIndex) {
            0 -> ""
            else -> includeDirectories.getOrNull(dirIndex - 1) ?: ""
        }
        if (directory.isEmpty()) fileEntry.fileName
        else "${directory}/${fileEntry.fileName}"
    }
}
