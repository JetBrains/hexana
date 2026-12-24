package org.jetbrains.hexana.lsp.jsonrpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/** JSON-RPC 2.0 error codes the server uses; no new numeric codes are defined. */
object RpcCodes {
    const val PARSE_ERROR: Int = -32700
    const val INVALID_REQUEST: Int = -32600
    const val METHOD_NOT_FOUND: Int = -32601
    const val INVALID_PARAMS: Int = -32602
    const val INTERNAL_ERROR: Int = -32603
    const val SERVER_NOT_INITIALIZED: Int = -32002
    const val REQUEST_CANCELLED: Int = -32800
    const val REQUEST_FAILED: Int = -32803
}

/** A request that ends in a JSON-RPC error reply. */
open class RpcException(val code: Int, message: String, val data: JsonElement? = null) : RuntimeException(message)

/**
 * The connection's outgoing side and its running requests: one serialized writer, request id to
 * [Job], and `$/cancelRequest`. Every request gets exactly one reply, including a cancelled one.
 */
class JsonRpcEndpoint(private val output: OutputStream, private val scope: CoroutineScope) {
    private val writeLock = Any()
    private val running = ConcurrentHashMap<String, Job>()

    /** Called with a handler failure that is not an [RpcException] or a cancellation. */
    var onUnexpectedFailure: (String, Throwable) -> Unit = { _, _ -> }

    /** Writes [message]; a closed output is ignored, since the peer is gone. */
    fun send(message: JsonObject) {
        synchronized(writeLock) {
            try {
                LspFraming.write(output, message.toString())
            } catch (_: IOException) {
                // The client went away; the reader sees the end of input and stops the server.
            }
        }
    }

    fun reply(id: JsonElement, result: JsonElement) = send(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        },
    )

    fun replyError(id: JsonElement, code: Int, message: String, data: JsonElement? = null) = send(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
                if (data != null) put("data", data)
            })
        },
    )

    fun notify(method: String, params: JsonElement) = send(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        },
    )

    /**
     * Runs [handler] as its own coroutine; its value or failure becomes the one reply to [id].
     *
     * The coroutine starts undispatched, so it is registered and inside the `try` before this function returns
     * and a cancellation at any later point is answered. [yield] then moves it off the caller's thread, and
     * throws instead of starting [handler] when the request is already cancelled.
     */
    fun launchRequest(id: JsonElement, method: String, handler: suspend () -> JsonElement) {
        val key = id.toString()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            running[key] = job
            try {
                yield()
                reply(id, handler())
            } catch (e: CancellationException) {
                replyError(id, RpcCodes.REQUEST_CANCELLED, "Request cancelled")
                throw e
            } catch (e: RpcException) {
                replyError(id, e.code, e.message ?: "", e.data)
            } catch (e: Throwable) {
                onUnexpectedFailure(method, e)
                replyError(id, RpcCodes.INTERNAL_ERROR, e.message ?: e.toString())
            } finally {
                // Only this request's entry: the client may already have sent another request with the same id.
                running.remove(key, job)
            }
        }
    }

    /** `$/cancelRequest`: cancels the request with [id], if it is still running. */
    fun cancel(id: JsonElement) {
        running[id.toString()]?.cancel()
    }

    /** Number of requests that [cancel] can still reach. */
    internal fun runningCount(): Int = running.size

    companion object {
        /** The `id` of a reply to a message whose id could not be read. */
        val NO_ID: JsonElement = JsonNull
    }
}
