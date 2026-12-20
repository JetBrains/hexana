package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.hexana.lsp.LspTestSupport.initializeFrame
import org.jetbrains.hexana.lsp.LspTestSupport.openDoc
import org.jetbrains.hexana.lsp.LspTestSupport.spawnServer
import org.jetbrains.hexana.lsp.LspTestSupport.string
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LifecycleTest {
    @Test
    fun `a request before initialize gets ServerNotInitialized`() {
        startServer(initialize = false).use { client ->
            val reply = client.call("hexana/open", buildJsonObject { put("path", "/nonexistent") })
            assertEquals(-32002, reply.err().code)
        }
    }

    @Test
    fun `initialize reports the server identity and the protocol limits`() {
        startServer(initialize = false).use { client ->
            val result = client.initialize().okObject()
            assertEquals("hexana-language-server", result["serverInfo"]!!.jsonObject.string("name"))
            val hexana = result["capabilities"]!!.jsonObject["experimental"]!!.jsonObject["hexana"]!!.jsonObject
            assertEquals(2, hexana["protocolVersion"]!!.jsonPrimitive.int)
            assertEquals(1_048_576, hexana["maxReadBytes"]!!.jsonPrimitive.int)
            assertEquals(5_000, hexana["maxRowsPerPage"]!!.jsonPrimitive.int)
            assertEquals(65_536, hexana["maxSearchPatternBytes"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `a different protocol version is rejected with InvalidParams`() {
        startServer(initialize = false).use { client ->
            assertEquals(-32602, client.initialize(protocolVersion = 1).err().code)
        }
    }

    @Test
    fun `shutdown then exit exits with 0`() {
        startServer().use { client ->
            assertEquals(0, client.shutdownAndExit())
        }
    }

    @Test
    fun `exit without shutdown exits with 1`() {
        startServer().use { client ->
            client.notify("exit")
            assertEquals(1, client.exitCode.get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `an unknown request gets MethodNotFound and the server keeps serving`() {
        startServer().use { client ->
            assertEquals(-32601, client.call("hexana/doesNotExist").err().code)
            assertEquals(-32601, client.call("textDocument/hover", buildJsonObject { put("x", 1) }).err().code)
            assertEquals(0, client.shutdownAndExit())
        }
    }

    @Test
    fun `unknown notifications are ignored without any reply`() {
        startServer().use { client ->
            val before = client.received.size
            client.notify("\$/setTrace", buildJsonObject { put("value", "off") })
            client.notify("\$/foo")
            client.notify("workspace/unknownThing", buildJsonObject { put("x", 1) })
            // A request sent after them is answered, and that reply is the only new message.
            assertEquals(-32601, client.call("hexana/doesNotExist").err().code)
            Thread.sleep(300)
            assertEquals(before + 1, client.received.size, "notifications must not be answered: ${client.received}")
            assertEquals(0, client.shutdownAndExit())
        }
    }

    @Test
    fun `end of input returns from run and closes every mapping`() {
        LspTempDir().use { dir ->
            startServer().use { client ->
                client.openDoc(dir.patternFile())
                assertEquals(1, client.server.openMappingCount())
                client.closeInput()
                assertEquals(1, client.exitCode.get(5, TimeUnit.SECONDS))
                assertEquals(0, client.server.openMappingCount())
            }
        }
    }

    @Test
    fun `the server returns when the initialize processId dies`() {
        LspTempDir().use { dir ->
            val alive = AtomicBoolean(true)
            val config = testConfig(isProcessAlive = { alive.get() }, parentPollMillis = 50)
            startServer(config, initialize = false).use { client ->
                client.initialize(processId = 424_242L).ok()
                client.openDoc(dir.patternFile())
                assertEquals(1, client.server.openMappingCount())

                Thread.sleep(300)
                assertFailsWith<TimeoutException>("must keep running while the parent is alive") {
                    client.exitCode.get(0, TimeUnit.MILLISECONDS)
                }

                alive.set(false)
                assertEquals(1, client.exitCode.get(5, TimeUnit.SECONDS))
                assertEquals(0, client.server.openMappingCount())
            }
        }
    }

    @Test
    fun `the launched process reports the version the launcher passes as serverInfo version`() {
        val process = spawnServer("-Dhexana.version=9.8.7")
        try {
            process.outputStream.apply {
                write(initializeFrame())
                flush()
            }
            val reply = assertNotNull(LspTestClient.readFrame(process.inputStream), "no initialize reply")
            val serverInfo = Json.parseToJsonElement(reply).jsonObject["result"]!!.jsonObject["serverInfo"]!!.jsonObject
            assertEquals("9.8.7", serverInfo.string("version"))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `the real process exits within 5 s when its stdin closes`() {
        val process = spawnServer()
        try {
            process.outputStream.apply {
                write(initializeFrame())
                flush()
            }
            val reply = LspTestClient.readFrame(process.inputStream)
            assertTrue(reply != null && reply.contains("hexana-language-server"), "initialize reply: $reply")

            process.outputStream.close()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "server still running 5 s after stdin closed")
        } finally {
            process.destroyForcibly()
        }
    }
}
