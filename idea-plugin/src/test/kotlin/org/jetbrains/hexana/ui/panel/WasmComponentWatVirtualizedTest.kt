package org.jetbrains.hexana.ui.panel

import com.intellij.testFramework.UsefulTestCase
import org.jetbrains.hexana.document.format.BinaryChunk
import org.jetbrains.hexana.document.format.RenderTokenKind
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider

class WasmComponentWatVirtualizedTest : UsefulTestCase() {

    // Real artifact (wasm-tools parse): a glue-only component with one func
    // import, a record type, a func type, and one export — no core modules.
    private val glueComponent = (
        "0061736d0d000100070501400001000a17010012696d706f72742d66756e632d68616e646c6501000" +
            "71d02720207726571756573747908726573706f6e736573400101787900730b0c01000668616e646c65030100"
        ).hexToByteArray()

    private fun chunkData(): ComponentWatChunkData =
        buildComponentWatChunks(WasmComponentBinaryProvider(glueComponent.toCommonByteBuffer()))

    private fun ComponentWatChunkData.lineText(chunk: BinaryChunk): String =
        linesByChunk[chunk.id].orEmpty().joinToString("") { it.text }

    fun testSectionsAndRecordsAreDecoded() {
        val data = chunkData()
        val tree = data.chunkTree
        assertTrue(tree.totalChunks > 0)

        val headers = (0 until tree.totalChunks).map { tree.chunkAt(it) }
            .filterIsInstance<BinaryChunk.SectionHeader>()
            .map { ComponentSectionKinds.displayName(it.kind) }
        assertContainsElements(headers, "Import", "Types", "Export")

        val lines = (0 until tree.totalChunks).map { tree.chunkAt(it) }
            .filterIsInstance<BinaryChunk.Element>()
            .map { data.lineText(it) }
        assertTrue(lines.any { it.contains("(component") })
        assertTrue(lines.any { it.contains("(import \"import-func-handle\"") })
        assertTrue(lines.any { it.contains("(record (field \"request\" u32) (field \"response\" string))") })
        assertTrue(lines.any { it.contains("(func (param \"x\" u32) (result string))") })
        assertTrue(lines.any { it.contains("(export \"handle\"") })
    }

    fun testChunkIdsAreUnique() {
        val tree = chunkData().chunkTree
        val ids = (0 until tree.totalChunks).map { tree.chunkAt(it).id }
        assertEquals(ids.size, ids.toSet().size)
    }

    fun testImportElementCarriesClickableOffset() {
        val data = chunkData()
        val tree = data.chunkTree
        val importElement = (0 until tree.totalChunks).map { tree.chunkAt(it) }
            .filterIsInstance<BinaryChunk.Element>()
            .single { it.displayName == "import-func-handle" }
        val offsetToken = data.linesByChunk[importElement.id].orEmpty()
            .single { it.kind == RenderTokenKind.OFFSET_ANNOTATION }
        assertEquals(importElement.byteRange.first, offsetToken.sourceOffset)
        assertTrue(importElement.byteRange.first > 0L)
    }

    // ---- canon entries and per-entry decode failures ----

    private fun elementsOf(bytes: ByteArray, kindBase: String): Pair<ComponentWatChunkData, List<BinaryChunk.Element>> {
        val data = buildComponentWatChunks(WasmComponentBinaryProvider(bytes.toCommonByteBuffer()))
        val tree = data.chunkTree
        val elements = (0 until tree.totalChunks).map { tree.chunkAt(it) }
            .filterIsInstance<BinaryChunk.Element>()
            .filter { it.kind.id.substringBefore('#') == kindBase }
        return data to elements
    }

    /**
     * ```
     * 08 0a 02                ; section_8(vec(<canon>)), 2 entries, content at 10
     *    00 00 00 00 00       ; @11 canon ::= 0x00 0x00 f opts ft  -> (canon lift (core func 0) (type 0))
     *    01 00 00 00          ; @16 canon ::= 0x01 0x00 f opts     -> (canon lower (func 0))
     * ```
     */
    fun testCanonSectionRendersOneElementPerEntry() {
        val bytes = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00,
            0x08, 0x0A, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00,
        )
        val (data, canon) = elementsOf(bytes, "component.canon")
        assertEquals(2, canon.size)
        assertEquals(listOf("lift", "lower"), canon.map { it.displayName })
        assertEquals(listOf(11L, 16L), canon.map { it.byteRange.first })
        val text = canon.map { data.lineText(it) }
        assertTrue(text[0], text[0].contains("(canon lift (core func 0) (type 0))"))
        assertTrue(text[1], text[1].contains("(canon lower (func 0))"))
        assertFalse(text.any { it.contains("not decoded") })
    }

    /**
     * ```
     * 07 04 03                ; section_7(vec(<type>)), 3 entries announced, content at 10
     *    79                   ; @11 u32
     *    73                   ; @12 string
     *    ff                   ; @13 not a defined type discriminator
     * ```
     */
    fun testCorruptTypeSectionKeepsDecodedPrefixAndMarksFailingEntry() {
        val bytes = byteArrayOf(
            0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00,
            0x07, 0x04, 0x03, 0x79, 0x73, 0xFF.toByte(),
        )
        val (data, types) = elementsOf(bytes, "component.type")
        val text = types.map { data.lineText(it) }
        assertEquals(text.toString(), 3, types.size)
        assertTrue(text[0], text[0].contains("(type u32)"))
        assertTrue(text[1], text[1].contains("(type string)"))
        assertTrue(text[2], text[2].contains("could not be decoded"))
        assertEquals(13L, types[2].byteRange.first)
        val offsetToken = data.linesByChunk[types[2].id].orEmpty().single { it.kind == RenderTokenKind.OFFSET_ANNOTATION }
        assertEquals(13L, offsetToken.sourceOffset)
        assertFalse(text.any { it.contains("decode failed") })
    }

    fun testWatLineLexerSplitsStringsCommentsAndIdentifiers() {
        val tokens = watLineTokens("(type (own \$#type4) (; 4 ;)) \"name\"")
        assertTrue(tokens.any { it.kind == RenderTokenKind.IDENTIFIER && it.text == "\$#type4" })
        assertTrue(tokens.any { it.kind == RenderTokenKind.COMMENT && it.text == "(; 4 ;)" })
        assertTrue(tokens.any { it.kind == RenderTokenKind.STRING && it.text == "\"name\"" })
        assertTrue(tokens.any { it.kind == RenderTokenKind.KEYWORD && it.text == "type" })
    }
}