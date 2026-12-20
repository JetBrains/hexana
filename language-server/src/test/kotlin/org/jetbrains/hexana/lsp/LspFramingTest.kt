package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.hexana.lsp.LspTestSupport.initializeFrame
import org.jetbrains.hexana.lsp.LspTestSupport.spawnServer
import org.jetbrains.hexana.lsp.jsonrpc.LspFrameReader
import org.jetbrains.hexana.lsp.jsonrpc.LspFraming
import org.jetbrains.hexana.lsp.jsonrpc.LspFramingException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LspFramingTest {
    /** Hands out one byte per read, as a slow pipe does. */
    private class OneByteAtATime(private val bytes: ByteArray) : InputStream() {
        private var position = 0

        override fun read(): Int = if (position < bytes.size) bytes[position++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val next = read()
            if (next < 0) return -1
            b[off] = next.toByte()
            return 1
        }
    }

    private fun framed(body: String): ByteArray = ByteArrayOutputStream().also { LspFraming.write(it, body) }.toByteArray()

    @Test
    fun `write emits a Content-Length header, a blank line and the body`() {
        val body = """{"jsonrpc":"2.0","id":1,"result":null}"""
        val text = framed(body).decodeToString()
        assertEquals("Content-Length: ${body.length}\r\n\r\n$body", text)
    }

    @Test
    fun `one message is read back`() {
        val body = """{"jsonrpc":"2.0","method":"initialized","params":{}}"""
        val reader = LspFrameReader(ByteArrayInputStream(framed(body)))
        assertEquals(body, reader.read())
        assertNull(reader.read())
    }

    @Test
    fun `two messages in one read come out in order`() {
        val first = """{"id":1}"""
        val second = """{"id":2,"method":"x"}"""
        val reader = LspFrameReader(ByteArrayInputStream(framed(first) + framed(second)))
        assertEquals(first, reader.read())
        assertEquals(second, reader.read())
        assertNull(reader.read())
    }

    @Test
    fun `a message split across reads is reassembled`() {
        val first = """{"id":1,"method":"hexana/open","params":{"path":"/tmp/a"}}"""
        val second = """{"id":2}"""
        val reader = LspFrameReader(OneByteAtATime(framed(first) + framed(second)))
        assertEquals(first, reader.read())
        assertEquals(second, reader.read())
        assertNull(reader.read())
    }

    @Test
    fun `Content-Length counts UTF-8 bytes, not characters`() {
        val body = "{\"text\":\"h\u00e9llo \u20ac \uD83D\uDE00\"}"
        val bytes = body.encodeToByteArray()
        assertNotEquals(body.length, bytes.size, "fixture must contain multi-byte characters")

        val wire = framed(body)
        val header = wire.decodeToString(0, wire.indexOfFirst { it == '\r'.code.toByte() })
        assertEquals("Content-Length: ${bytes.size}", header)

        assertEquals(body, LspFrameReader(ByteArrayInputStream(wire)).read())
        assertEquals(body, LspFrameReader(OneByteAtATime(wire)).read())
    }

    @Test
    fun `extra headers are tolerated`() {
        val body = """{"id":3}"""
        val wire = "Content-Type: application/vscode-jsonrpc; charset=utf-8\r\nContent-Length: ${body.length}\r\n\r\n$body"
        assertEquals(body, LspFrameReader(ByteArrayInputStream(wire.encodeToByteArray())).read())
    }

    @Test
    fun `a frame without Content-Length is an error`() {
        val wire = "X-Other: 1\r\n\r\n{}".encodeToByteArray()
        assertFailsWith<LspFramingException> { LspFrameReader(ByteArrayInputStream(wire)).read() }
    }

    @Test
    fun `a bare blank line is an error`() {
        assertFailsWith<LspFramingException> { LspFrameReader(ByteArrayInputStream("\r\n{}".encodeToByteArray())).read() }
    }

    @Test
    fun `a non numeric Content-Length is an error`() {
        val wire = "Content-Length: abc\r\n\r\n{}".encodeToByteArray()
        assertFailsWith<LspFramingException> { LspFrameReader(ByteArrayInputStream(wire)).read() }
    }

    @Test
    fun `a body cut short is an error`() {
        val wire = "Content-Length: 50\r\n\r\n{\"id\":1}".encodeToByteArray()
        assertFailsWith<LspFramingException> { LspFrameReader(ByteArrayInputStream(wire)).read() }
    }

    @Test
    fun `a clean end of stream between frames is null`() {
        assertNull(LspFrameReader(ByteArrayInputStream(ByteArray(0))).read())
    }

    @Test
    fun `nothing but frames goes to stdout`() {
        val process = spawnServer()
        try {
            val shutdown = LspTestClient.frame("""{"jsonrpc":"2.0","id":2,"method":"shutdown"}""")
            val exit = LspTestClient.frame("""{"jsonrpc":"2.0","method":"exit"}""")
            val initialized = LspTestClient.frame("""{"jsonrpc":"2.0","method":"initialized","params":{}}""")
            process.outputStream.apply {
                write(initializeFrame() + initialized + shutdown + exit)
                flush()
            }
            val stdout = CompletableFuture.supplyAsync { process.inputStream.readAllBytes() }.get(30, TimeUnit.SECONDS)
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "server did not exit after shutdown and exit")
            assertEquals(0, process.exitValue())

            // Every byte must belong to a frame: parse the whole of stdout with an independent reader.
            val input = ByteArrayInputStream(stdout)
            val bodies = ArrayList<String>()
            while (true) bodies.add(LspTestClient.readFrame(input) ?: break)
            assertEquals(0, input.available(), "bytes left over after the last frame")
            val messages = bodies.map { Json.parseToJsonElement(it).jsonObject }
            assertTrue(messages.size >= 2, "expected the initialize and shutdown replies, got ${messages.size}")
            assertTrue(messages.all { it["jsonrpc"]?.jsonPrimitive?.content == "2.0" })
            val ids = messages.filter { it.containsKey("id") }.map { it["id"]!!.jsonPrimitive.content }
            assertContentEquals(listOf("1", "2"), ids.take(2))
        } finally {
            process.destroyForcibly()
        }
    }
}
