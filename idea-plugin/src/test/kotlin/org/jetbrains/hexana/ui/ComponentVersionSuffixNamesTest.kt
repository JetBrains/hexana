package org.jetbrains.hexana.ui

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.ui.panel.NodeKind
import org.jetbrains.hexana.ui.panel.buildComponentWatChunks
import org.jetbrains.hexana.ui.panel.buildDependencyGraph

/** Component import and export names shown by the IDE include the `version-suffix` attribute. */
class ComponentVersionSuffixNamesTest : UsefulTestCase() {

    private val names = listOf("wasi:http/types@0.2.6", "a:b/c@1.0.0", "plain")
    private val provider = WasmComponentBinaryProvider(versionSuffixComponent().toCommonByteBuffer())

    fun testDependencyGraphLabels() {
        val nodes = buildDependencyGraph(provider).nodes

        assertEquals(names, nodes.values.filter { it.kind == NodeKind.IMPORT }.map { it.label })
        assertEquals(names, nodes.values.filter { it.kind == NodeKind.EXPORT }.map { it.label })
        assertEquals(listOf("import:0", "import:1", "import:2", "export:0", "export:1", "export:2"), nodes.keys.toList())
    }

    fun testStructureViewElements() {
        val (imports, exports) = buildWasmComponentElements(provider, editor = null).map { folder ->
            folder.getChildren().map { it.presentation.presentableText }
        }

        assertEquals(names.mapIndexed { i, name -> "$name (ComponentImport $i)" }, imports)
        assertEquals(names.mapIndexed { i, name -> "$name (ComponentExport $i)" }, exports)
    }

    fun testVirtualizedWatElementNamesAndLines() {
        val data = buildComponentWatChunks(provider)
        val tree = data.chunkTree
        val elements = (0 until tree.totalChunks).map { tree.chunkAt(it) }.filterIsInstance<BinaryChunk.Element>()

        for (keyword in listOf("import", "export")) {
            val records = elements.filter { it.kind.id.substringBefore('#') == "component.$keyword" }
            assertEquals(names, records.map { it.displayName })
            val lines = records.map { record -> data.linesByChunk[record.id].orEmpty().joinToString("") { it.text } }
            assertEquals(names, lines.map { it.substringAfter("($keyword \"").substringBefore('"') })
        }
    }
}

/**
 * A component importing and exporting an instance under each of [names], given as name to `version-suffix`.
 * ```
 * externname ::= 0x00 len name | 0x02 len name 0x01 (0x01 len version-suffix)
 * import     ::= externname 0x05 0x00           (instance (type 0))
 * export     ::= externname 0x05 0x00 0x00      (instance 0), no extern type
 * ```
 */
internal fun versionSuffixComponent(
    names: List<Pair<String, String?>> = listOf("wasi:http/types@0.2" to ".6", "a:b/c@1.0.0" to null, "plain" to null),
): ByteArray {
    fun name(value: String) = byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
    val externNames = names.map { (name, suffix) ->
        if (suffix == null) byteArrayOf(0x00) + name(name) else byteArrayOf(0x02) + name(name) + byteArrayOf(0x01, 0x01) + name(suffix)
    }
    fun section(id: Int, vararg tail: Byte): ByteArray {
        val content = externNames.fold(byteArrayOf(names.size.toByte())) { bytes, name -> bytes + name + tail }
        return byteArrayOf(id.toByte(), content.size.toByte()) + content
    }
    return byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00) + section(10, 0x05, 0x00) + section(11, 0x05, 0x00, 0x00)
}
