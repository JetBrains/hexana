package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.hexana.lsp.LspTestSupport.initializeFrame
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.spawnServer
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A malformed message must not stop the server: the next request is still answered. A body nested too deep to parse
 * does stop it, and then the server ends instead of hanging.
 */
class MalformedMessageTest {
    /**
     * Sends each of [bodies] to its own initialized server, followed by a request the reader thread answers itself.
     * Checks that the server wrote [expectedErrors] for the body and then the reply to the request, nothing else.
     */
    private fun assertStillServing(bodies: Map<String, String>, expectedErrors: List<Int> = emptyList()) {
        val outcomes = bodies.mapValues { (_, body) ->
            startServer().use { client ->
                client.received.clear()
                client.sendRaw(LspTestClient.frame(body))
                runCatching {
                    client.call("hexana/noSuchMethod")
                    client.received.map { it["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int }
                }.getOrElse { it.toString() }
            }
        }
        assertEquals<Map<String, Any>>(bodies.mapValues { expectedErrors + -32601 }, outcomes)
    }

    private fun notification(method: String, params: String) = """{"jsonrpc":"2.0","method":"$method","params":$params}"""

    @Test
    fun `a cancel notification with malformed params is ignored`() {
        val params = listOf(
            "[]", "[1]", "\"text\"", "1", "true", "null",
            "{}", """{"id":null}""", """{"id":{}}""", """{"id":{"a":1}}""", """{"id":[]}""", """{"id":[1]}""", """{"id":true}""",
        )
        val noParams = """{"jsonrpc":"2.0","method":"${'$'}/cancelRequest"}"""
        assertStillServing(params.associateWith { notification("\$/cancelRequest", it) } + ("no params" to noParams))
    }

    @Test
    fun `a cancel notification with a deeply nested id is ignored`() {
        // The parser keeps nested objects on the heap, so it accepts any depth; `toString` of the id would overflow the stack.
        val id = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)
        assertStillServing(mapOf("deep id" to notification("\$/cancelRequest", """{"id":$id}""")))
    }

    @Test
    fun `a request with a string id can be cancelled`() {
        LspTempDir().use { dir ->
            val opening = CountDownLatch(1)
            val cancelled = CountDownLatch(1)
            val factory = ProviderFactory { kind, head, path, fileSize, source ->
                opening.countDown()
                check(cancelled.await(10, TimeUnit.SECONDS)) { "the open was never cancelled" }
                ProviderFactory.DEFAULT.create(kind, head, path, fileSize, source)
            }
            startServer(testConfig(providerFactory = factory)).use { client ->
                client.received.clear()
                val params = buildJsonObject { put("path", dir.patternFile().toString()) }
                client.sendRaw(LspTestClient.frame("""{"jsonrpc":"2.0","id":"77","method":"hexana/open","params":$params}"""))
                assertTrue(opening.await(10, TimeUnit.SECONDS), "the open never started")
                client.sendRaw(LspTestClient.frame(notification("\$/cancelRequest", """{"id":"77"}""")))
                // Answered by the reader thread, so its reply means the cancel took effect.
                assertEquals(-32601, client.call("hexana/noSuchMethod").err().code)
                client.received.clear()
                cancelled.countDown()

                val reply = assertNotNull(client.received.poll(10, TimeUnit.SECONDS), "the cancelled request was not answered")
                assertEquals<JsonElement?>(JsonPrimitive("77"), reply["id"])
                assertEquals(-32800, reply["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            }
        }
    }

    @Test
    fun `a body nested too deep to parse ends the server`() {
        startServer().use { client ->
            client.sendRaw(LspTestClient.frame(TOO_DEEP_TO_PARSE))
            assertEquals(1, client.exitCode.get(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `the real process reports the error that ended it on stderr`() {
        val process = spawnServer(stderr = ProcessBuilder.Redirect.PIPE)
        try {
            val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
            process.outputStream.apply {
                write(initializeFrame())
                write(LspTestClient.frame(TOO_DEEP_TO_PARSE))
                flush()
            }
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the server hangs after its reader failed")
            assertEquals(1, process.exitValue())
            val text = errors.get(10, TimeUnit.SECONDS)
            assertTrue("StackOverflowError" in text, "stderr: ${text.take(2_000)}")
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `malformed watched-files params are ignored`() {
        val params = listOf("[]", "\"text\"", "1", "null", "{}", """{"changes":null}""", """{"changes":{}}""")
        assertStillServing(params.associateWith { notification("workspace/didChangeWatchedFiles", it) })
    }

    @Test
    fun `malformed watched-files entries do not hide a valid one after them`() {
        LspTempDir().use { dir ->
            startServer().use { client ->
                val file = dir.patternFile()
                val docId = client.openDoc(file)
                // Windows refuses to delete a mapped file; the event alone marks the document deleted.
                if (!ParityFixtures.isWindows) Files.delete(file)
                val malformed = """null,1,[],{},{"uri":[],"type":1},{"uri":"file:///x","type":{}},{"uri":"not a uri","type":1}"""
                val changes = """{"changes":[$malformed,{"uri":"${file.toUri()}","type":3}]}"""
                // The handler runs in its own coroutine, so only the notification shows that it got past the malformed entries.
                client.sendRaw(LspTestClient.frame(notification("workspace/didChangeWatchedFiles", changes)))
                assertEquals("deleted", ParityWire.awaitDocumentChanged(client, docId))
            }
        }
    }

    @Test
    fun `an initialized notification with malformed params is ignored`() {
        val params = listOf("[]", "\"text\"", "1", "null")
        assertStillServing(params.associateWith { notification("initialized", it) })
    }

    @Test
    fun `a message whose method is not a string is ignored`() {
        val methods = listOf("null", "1", "[]", "{}")
        assertStillServing(methods.associateWith { """{"jsonrpc":"2.0","method":$it,"params":{}}""" })
    }

    @Test
    fun `a body that is not a JSON object gets a parse error`() {
        val bodies = listOf("", "{", "[]", "[1]", "null", "1", "\"text\"")
        assertStillServing(bodies.associateWith { it }, expectedErrors = listOf(-32700))
    }

    @Test
    fun `initialize with malformed params gets InvalidParams and can be repeated`() {
        val params = listOf(
            "[]", "\"text\"", "1", "null", "{}", """{"initializationOptions":[]}""", """{"initializationOptions":{"protocolVersion":{}}}""",
        )
        for (value in params) {
            startServer(initialize = false).use { client ->
                assertEquals(-32602, client.call("initialize", Json.parseToJsonElement(value)).err().code, value)
                client.initialize().ok()
            }
        }
    }

    private companion object {
        /** The parser recurses into nested arrays; this depth needs far more stack than any default thread has. */
        val TOO_DEEP_TO_PARSE: String = "[".repeat(1_000_000)
    }
}
