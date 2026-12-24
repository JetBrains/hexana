package org.jetbrains.hexana.vscode

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import kotlin.test.Test
import kotlin.test.assertEquals

/** Component import and export names shown by the web UI include the `version-suffix` attribute. */
class ComponentVersionSuffixNamesTest {
    @Test
    fun dependencyGraphLabelsCarryTheFullVersion() {
        val names = listOf("wasi:http/types@0.2.6", "a:b/c@1.0.0", "plain")
        val nodes = buildDependencyGraph(WasmComponentBinaryProvider(versionSuffixComponent().toCommonByteBuffer())).nodes

        assertEquals(names, nodes.values.filter { it.kind == NodeKind.IMPORT }.map { it.label })
        assertEquals(names, nodes.values.filter { it.kind == NodeKind.EXPORT }.map { it.label })
        assertEquals(listOf("import:0", "import:1", "import:2", "export:0", "export:1", "export:2"), nodes.keys.toList())
    }
}

/**
 * A component importing and exporting the instances `wasi:http/types@0.2` with version-suffix `.6`,
 * `a:b/c@1.0.0` and `plain`.
 * ```
 * externname ::= 0x00 len name | 0x02 len name 0x01 (0x01 len version-suffix)
 * import     ::= externname 0x05 0x00           (instance (type 0))
 * export     ::= externname 0x05 0x00 0x00      (instance 0), no extern type
 * ```
 */
private fun versionSuffixComponent(): ByteArray {
    fun name(value: String) = byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
    val names = listOf(
        byteArrayOf(0x02) + name("wasi:http/types@0.2") + byteArrayOf(0x01, 0x01) + name(".6"),
        byteArrayOf(0x00) + name("a:b/c@1.0.0"),
        byteArrayOf(0x00) + name("plain"),
    )
    fun section(id: Int, vararg tail: Byte): ByteArray {
        val content = names.fold(byteArrayOf(names.size.toByte())) { bytes, name -> bytes + name + tail }
        return byteArrayOf(id.toByte(), content.size.toByte()) + content
    }
    return byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00) + section(10, 0x05, 0x00) + section(11, 0x05, 0x00, 0x00)
}
