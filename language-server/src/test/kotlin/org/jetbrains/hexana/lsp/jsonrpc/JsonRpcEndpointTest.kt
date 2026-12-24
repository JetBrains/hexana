package org.jetbrains.hexana.lsp.jsonrpc

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Every request gets exactly one reply, however it ends. */
class JsonRpcEndpointTest {
    /** Runs dispatched coroutines only when the test says so. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks += block
        }

        fun runAll() {
            while (true) (tasks.removeFirstOrNull() ?: return).run()
        }
    }

    private val id = JsonPrimitive(1)
    private val dispatcher = ManualDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val output = ByteArrayOutputStream()
    private val rpc = JsonRpcEndpoint(output, scope)

    /** The replies written so far, each as its error code or its result. */
    private fun replies(): List<Int> {
        val reader = LspFrameReader(ByteArrayInputStream(output.toByteArray()))
        return generateSequence { reader.read() }.map { body ->
            val message = Json.parseToJsonElement(body).jsonObject
            assertEquals<JsonElement?>(id, message["id"])
            (message["error"]?.jsonObject?.get("code") ?: message["result"]!!).jsonPrimitive.int
        }.toList()
    }

    private fun assertReplied(vararg expected: Int) = assertEquals(expected.toList(), replies())

    @Test
    fun `a request cancelled before it is dispatched gets one reply and never starts`() {
        var started = false
        rpc.launchRequest(id, "test") {
            started = true
            JsonPrimitive(7)
        }
        assertFalse(started, "the handler must not run on the caller's thread")
        rpc.cancel(id)
        dispatcher.runAll()
        assertReplied(RpcCodes.REQUEST_CANCELLED)
        assertFalse(started, "a cancelled request must not start its work")
    }

    @Test
    fun `a request cancelled while it runs gets one reply`() {
        rpc.launchRequest(id, "test") { awaitCancellation() }
        dispatcher.runAll()
        assertReplied()
        rpc.cancel(id)
        dispatcher.runAll()
        assertReplied(RpcCodes.REQUEST_CANCELLED)
    }

    @Test
    fun `a result that is ready when the cancel arrives is still the reply`() {
        rpc.launchRequest(id, "test") {
            rpc.cancel(id)
            JsonPrimitive(7)
        }
        dispatcher.runAll()
        assertReplied(7)
        rpc.cancel(id)
        assertReplied(7)
    }

    @Test
    fun `a failing handler gets one reply`() {
        rpc.launchRequest(id, "test") { throw RpcException(RpcCodes.INVALID_PARAMS, "bad") }
        dispatcher.runAll()
        rpc.launchRequest(id, "test") { error("unexpected") }
        dispatcher.runAll()
        assertReplied(RpcCodes.INVALID_PARAMS, RpcCodes.INTERNAL_ERROR)
    }

    @Test
    fun `requests before and after the scope is cancelled get one reply each`() {
        rpc.launchRequest(id, "test") { JsonPrimitive(7) }
        scope.cancel()
        rpc.launchRequest(id, "test") { JsonPrimitive(8) }
        dispatcher.runAll()
        assertReplied(RpcCodes.REQUEST_CANCELLED, RpcCodes.REQUEST_CANCELLED)
    }

    @Test
    fun `a request can be cancelled after another one with the same id has ended`() {
        rpc.launchRequest(id, "test") { JsonPrimitive(7) }
        rpc.launchRequest(id, "test") { awaitCancellation() }
        dispatcher.runAll()
        assertReplied(7)
        rpc.cancel(id)
        dispatcher.runAll()
        assertReplied(7, RpcCodes.REQUEST_CANCELLED)
    }

    @Test
    fun `no request stays registered after it completes, fails or is cancelled`() {
        val handlers = listOf<suspend () -> JsonElement>(
            { JsonPrimitive(7) },
            { throw RpcException(RpcCodes.INVALID_PARAMS, "bad") },
            { error("unexpected") },
            { awaitCancellation() },
        )
        handlers.forEachIndexed { i, handler -> rpc.launchRequest(JsonPrimitive(i), "test", handler) }
        assertEquals(handlers.size, rpc.runningCount())
        dispatcher.runAll()
        assertEquals(1, rpc.runningCount(), "only the request that waits is still running")
        rpc.cancel(JsonPrimitive(handlers.lastIndex))
        dispatcher.runAll()
        assertEquals(0, rpc.runningCount())

        rpc.launchRequest(id, "test") { JsonPrimitive(7) }
        rpc.cancel(id)
        dispatcher.runAll()
        assertEquals(0, rpc.runningCount(), "a request cancelled before it is dispatched must be forgotten too")
    }
}
