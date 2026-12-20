package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.lsp.LspTestSupport.namedPlaceholderIds
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.placeholderIds
import org.jetbrains.hexana.lsp.LspTestSupport.readRange
import org.jetbrains.hexana.lsp.LspTestSupport.readRangeBytes
import org.jetbrains.hexana.lsp.LspTestSupport.tab
import org.jetbrains.hexana.lsp.LspTestSupport.tableRows
import org.jetbrains.hexana.providers.BinaryProvider
import org.jetbrains.hexana.providers.BinaryProviderKind
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The parse gate: a provider whose parse throws gives one `parseFailed` message on
 * `hexana/structure`, and every tab-side request answers `parseFailed` with the same message, never
 * `tabFailed`. Byte requests keep working. A second `hexana/structure` recomputes.
 */
class StructureFailureTest {
    private fun RpcError.message(): String = (data as JsonObject)["message"]!!.jsonPrimitive.content

    /** Builds the provider the default way, or throws [PARSE_MESSAGE] while [failing] is set. */
    private class FailingParseFactory : ProviderFactory {
        @Volatile
        var failing: Boolean = true
        val calls = AtomicInteger()

        override fun create(
            kind: BinaryProviderKind,
            head: CommonByteBuffer,
            path: String,
            fileSize: Long,
            source: LargeBytes,
        ): BinaryProvider {
            calls.incrementAndGet()
            if (failing) throw IllegalStateException(PARSE_MESSAGE)
            return ProviderFactory.DEFAULT.create(kind, head, path, fileSize, source)
        }
    }

    private fun LspTestClient.structure(docId: String): RpcReply = docRequest("hexana/structure", docId, 30_000)

    private fun LspTestClient.search(docId: String, pattern: ByteArray): RpcReply = docRequest("hexana/search", docId) {
        put("pattern", Base64.getEncoder().encodeToString(pattern))
        put("from", 0L)
        put("reverse", false)
    }

    private fun assertParseFailed(reply: RpcReply, what: String) {
        val error = reply.err()
        assertEquals(-32803, error.code, "$what: code")
        assertEquals("parseFailed", error.kind, "$what: kind (never tabFailed when the parse failed)")
        assertEquals(PARSE_MESSAGE, error.message(), "$what: the gate's message")
    }

    @Test
    fun `a failing parse answers parseFailed everywhere with one message, and bytes still work`() {
        LspTempDir().use { dir ->
            val factory = FailingParseFactory()
            val tabs = InjectedTabsProvider(listOf("A", "B"))
            startServer(testConfig(tabProviders = listOf(tabs), providerFactory = factory)).use { client ->
                val file = dir.patternFile()
                val docId = client.openDoc(file)

                assertParseFailed(client.structure(docId), "hexana/structure")
                assertParseFailed(client.docRequest("hexana/tabs", docId), "hexana/tabs")
                assertParseFailed(client.tab(docId, "0:A"), "hexana/tab 0:A")
                assertParseFailed(client.tab(docId, "0:B"), "hexana/tab 0:B")
                assertParseFailed(client.tableRows(docId, "0:A"), "hexana/tableRows 0:A")

                assertContentEquals(LspTestSupport.patternBytes(64), readRangeBytes(client.readRange(docId, 0, 64)))
                // The pattern repeats every 251 bytes, so the first hit of bytes 9..16 is at offset 9.
                val needle = LspTestSupport.patternBytes(64).copyOfRange(9, 17)
                assertEquals(9L, client.search(docId, needle).okObject().wireLong("offset"))
            }
        }
    }

    @Test
    fun `a second structure request recomputes the gate, and then tabs are served`() {
        LspTempDir().use { dir ->
            val factory = FailingParseFactory()
            val tabs = InjectedTabsProvider(listOf("A"))
            startServer(testConfig(tabProviders = listOf(tabs), providerFactory = factory)).use { client ->
                val docId = client.openDoc(dir.patternFile())
                assertParseFailed(client.structure(docId), "first hexana/structure")

                factory.failing = false
                val structure = client.structure(docId).okObject()
                assertNotNull(structure["coverage"], "the recomputed structure has a coverage")

                assertEquals(listOf("0:A"), client.namedPlaceholderIds(docId))
                assertEquals(1, client.tab(docId, "0:A").okObject()["tabs"]!!.jsonArray.size)
                assertEquals(5, client.tableRows(docId, "0:A").okObject().wireInt("rowCount"))
            }
        }
    }

    @Test
    fun `with a good parse a throwing tab answers tabFailed, not parseFailed`() {
        LspTempDir().use { dir ->
            val tabs = InjectedTabsProvider(listOf("A", "B"))
            tabs.failures["B"] = "boom in B"
            startServer(testConfig(tabProviders = listOf(tabs))).use { client ->
                val docId = client.openDoc(dir.patternFile())
                client.structure(docId).okObject()
                val failed = client.tab(docId, "0:B").err()
                assertEquals("tabFailed", failed.kind)
                assertTrue(failed.message().contains("boom in B"), "message was ${failed.message()}")
                assertEquals(1, client.tab(docId, "0:A").okObject()["tabs"]!!.jsonArray.size)
            }
        }
    }

    @Test
    fun `failStructure fails only hexana-structure, with the message test hook`() {
        val dir = Files.createTempDirectory("hexana-lsp-failstructure")
        try {
            val wasm = ParityFixtures.create(dir, "core Wasm").path
            startServer(testConfig(testHooks = TestHooks(failStructure = true))).use { client ->
                val docId = client.openDoc(wasm)
                val error = client.structure(docId).err()
                assertEquals(-32803, error.code)
                assertEquals("parseFailed", error.kind)
                assertEquals("test hook", error.message())

                // Tabs keep resolving normally.
                val placeholders = client.placeholderIds(docId)
                assertTrue(placeholders.isNotEmpty(), "core Wasm lists placeholders")
                for (id in placeholders) {
                    val reply = client.tab(docId, id, 30_000)
                    assertTrue(reply.error == null, "hexana/tab $id under failStructure: ${reply.error}")
                }
                assertContentEquals(WASM_MAGIC, readRangeBytes(client.readRange(docId, 0, 4)))
            }
        } finally {
            ParityFixtures.deleteQuietly(dir)
        }
    }

    // ---- truncated core Wasm: ends in a state, never a spinner ------------------------------------------------

    /**
     * The core fixture cut inside its code section: the file ends [CUT_INTO_CODE_PAYLOAD_PERCENT] percent of the
     * way into the code section payload. The fixture is committed, so the cut offset is fixed; the test computes it
     * from the section headers instead of hard-coding the number.
     *
     * Outcome pinned: `hexana/structure` answers a result with `coverage` (no `parseFailed`). The Wasm provider
     * is hardened against truncation (`WasmParseHardeningTest`): a cut section is recorded as a parse problem and
     * construction does not throw, so the parse gate succeeds.
     */
    private fun truncatedWasm(dir: Path): Pair<Path, Long> {
        val bytes = Files.readAllBytes(ParityFixtures.create(dir, "core Wasm").path)
        val (contentStart, contentSize) = assertNotNull(codeSection(bytes), "the core fixture has a code section")
        assertTrue(contentSize > 4, "code section payload of $contentSize bytes")
        val cut = contentStart + contentSize * CUT_INTO_CODE_PAYLOAD_PERCENT / 100
        assertTrue(cut > contentStart && cut < contentStart + contentSize, "cut $cut is inside the code section payload")
        val path = dir.resolve("truncated.wasm")
        Files.write(path, bytes.copyOfRange(0, cut.toInt()))
        return path to cut
    }

    /** The code section (id 10) payload start and size, walking the section headers from offset 8. */
    private fun codeSection(bytes: ByteArray): Pair<Long, Long>? {
        var p = 8
        while (p < bytes.size) {
            val id = bytes[p].toInt() and 0xff
            var size = 0L
            var shift = 0
            var q = p + 1
            while (true) {
                val b = bytes[q++].toInt() and 0xff
                size = size or ((b and 0x7f).toLong() shl shift)
                shift += 7
                if (b < 0x80) break
            }
            if (id == 10) return q.toLong() to size
            p = q + size.toInt()
        }
        return null
    }

    @Test
    fun `a core Wasm cut inside its code section answers a structure, never hangs, and reads work`() {
        val dir = Files.createTempDirectory("hexana-lsp-truncated-wasm")
        try {
            val (path, cut) = truncatedWasm(dir)
            startServer().use { client ->
                val opened = client.open(path.toString())
                assertEquals(cut, opened.wireLong("fileSize"))
                val docId = opened.wireStr("docId")

                val structure = client.structure(docId)
                val result = structure.okObject()
                assertNotNull(result["coverage"], "pinned outcome: a structure with coverage, got $structure")

                // No tab repeats a parse error: the gate succeeded, so no request may answer parseFailed.
                val placeholders = ParityWire.placeholders(client, docId)
                for (p in placeholders) {
                    val reply = client.tab(docId, p.wireStr("id"), 30_000)
                    assertTrue(reply.error?.kind != "parseFailed", "hexana/tab ${p.wireStr("id")}: ${reply.error}")
                }
                assertContentEquals(WASM_MAGIC, readRangeBytes(client.readRange(docId, 0, 4)))
                assertEquals(4, readRangeBytes(client.readRange(docId, cut - 4, 64)).size, "clipped at the cut")
            }
        } finally {
            ParityFixtures.deleteQuietly(dir)
        }
    }

    private companion object {
        const val PARSE_MESSAGE = "injected parse failure"
        const val CUT_INTO_CODE_PAYLOAD_PERCENT = 50L
        val WASM_MAGIC = byteArrayOf(0, 0x61, 0x73, 0x6d)
    }
}
