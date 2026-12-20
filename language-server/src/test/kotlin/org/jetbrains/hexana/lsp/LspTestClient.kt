package org.jetbrains.hexana.lsp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A JSON-RPC error reply. */
class RpcError(val code: Int, val message: String, val data: JsonElement?) {
    /** `data.kind` of a -32803 RequestFailed reply. */
    val kind: String? get() = (data as? JsonObject)?.get("kind")?.jsonPrimitive?.content

    override fun toString(): String = "RpcError($code, $message, $data)"
}

/** One reply: exactly one of [result] and [error] is set. */
class RpcReply(val result: JsonElement?, val error: RpcError?) {
    fun ok(): JsonElement = result ?: throw AssertionError("expected a result, got $error")
    fun okObject(): JsonObject = ok().jsonObject
    fun err(): RpcError = error ?: throw AssertionError("expected an error, got $result")
}

/**
 * Drives an in-process [HexanaLanguageServer] over piped streams with LSP framing written here
 * independently of the server's own framing code. Frames are encoded and decoded by this class so
 * that server tests do not depend on `LspFraming` being correct.
 */
class LspTestClient(val server: HexanaLanguageServer) : AutoCloseable {
    private val toServer = PipedOutputStream()
    private val serverIn = PipedInputStream(toServer, 1 shl 20)
    private val fromServer = PipedInputStream(1 shl 20)
    private val serverOut = PipedOutputStream(fromServer)
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<RpcReply>>()

    /** Notifications from the server, in arrival order. */
    val notifications = LinkedBlockingQueue<JsonObject>()

    /** Every raw message the server wrote, including replies with unknown ids. */
    val received = LinkedBlockingQueue<JsonObject>()

    /** The exit code [HexanaLanguageServer.run] returned. */
    val exitCode = CompletableFuture<Int>()

    private val serverThread = thread(name = "lsp-server", isDaemon = true) {
        val code = try {
            server.run(serverIn, serverOut)
        } catch (t: Throwable) {
            exitCode.completeExceptionally(t)
            return@thread
        } finally {
            runCatching { serverOut.close() }
        }
        exitCode.complete(code)
    }

    private val readerThread = thread(name = "lsp-client-reader", isDaemon = true) {
        try {
            while (true) {
                val body = readFrame(fromServer) ?: break
                val message = Json.parseToJsonElement(body).jsonObject
                received.add(message)
                val id = message["id"]
                if (message.containsKey("method")) {
                    notifications.add(message)
                } else if (id != null && id !is JsonNull) {
                    val error = message["error"]?.jsonObject?.let {
                        RpcError(it["code"]!!.jsonPrimitive.int, it["message"]?.jsonPrimitive?.content ?: "", it["data"])
                    }
                    pending.remove(id.jsonPrimitive.int)?.complete(RpcReply(message["result"], error))
                }
            }
        } catch (_: Throwable) {
            // Stream closed.
        }
        pending.values.forEach { it.completeExceptionally(IllegalStateException("server closed the stream")) }
    }

    /** Sends a request; the future completes with its reply. */
    fun request(method: String, params: JsonElement? = null): Pair<Int, CompletableFuture<RpcReply>> {
        val id = nextId.getAndIncrement()
        val future = CompletableFuture<RpcReply>()
        pending[id] = future
        // A server that already stopped never answers: surface why instead of timing out.
        // Replies written before the stop are still delivered: wait for the reader to drain first.
        exitCode.whenComplete { code, error ->
            thread(isDaemon = true) {
                readerThread.join(2_000)
                pending.remove(id)?.completeExceptionally(
                    IllegalStateException("server stopped (exit code $code) before replying to $method", error),
                )
            }
        }
        runCatching {
            send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                if (params != null) put("params", params)
            })
        }
        return id to future
    }

    /** Sends a request and waits up to [timeoutMs] for its reply. */
    fun call(method: String, params: JsonElement? = null, timeoutMs: Long = 10_000): RpcReply =
        request(method, params).second.get(timeoutMs, TimeUnit.MILLISECONDS)

    fun notify(method: String, params: JsonElement? = null) {
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            if (params != null) put("params", params)
        })
    }

    fun cancel(id: Int) = notify("\$/cancelRequest", buildJsonObject { put("id", id) })

    /** Writes a raw, already-framed byte sequence. */
    fun sendRaw(bytes: ByteArray) {
        synchronized(toServer) {
            toServer.write(bytes)
            toServer.flush()
        }
    }

    fun send(message: JsonObject) = sendRaw(frame(message.toString()))

    /** `initialize` with [protocolVersion] and an optional [processId], then `initialized`. */
    fun initialize(protocolVersion: Int = 2, processId: Long? = null): RpcReply {
        val reply = call("initialize", buildJsonObject {
            if (processId != null) put("processId", processId) else put("processId", JsonNull)
            put("rootUri", JsonNull)
            putJsonObject("capabilities") {}
            putJsonObject("initializationOptions") {
                put("protocolVersion", protocolVersion)
                put("clientVersion", "test")
            }
        })
        if (reply.error == null) notify("initialized", buildJsonObject {})
        return reply
    }

    /** `hexana/open`; returns the result object. */
    fun open(path: String, timeoutMs: Long = 10_000): JsonObject =
        call("hexana/open", buildJsonObject { put("path", path) }, timeoutMs).okObject()

    fun docRequest(method: String, docId: String, timeoutMs: Long = 10_000, extra: MutableMapBuilder.() -> Unit = {}): RpcReply =
        call(method, docParams(docId, extra), timeoutMs)

    /** The next server notification named [method], waiting up to [timeoutMs]. */
    fun awaitNotification(method: String, timeoutMs: Long = 5_000): JsonObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw AssertionError("no $method notification within $timeoutMs ms")
            val message = notifications.poll(left, TimeUnit.MILLISECONDS) ?: continue
            if (message["method"]?.jsonPrimitive?.content == method) return message
        }
    }

    /** `shutdown` + `exit`; returns the exit code. */
    fun shutdownAndExit(timeoutMs: Long = 5_000): Int {
        call("shutdown")
        notify("exit")
        return exitCode.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Closes the client side of the input, as a dying parent does. */
    fun closeInput() = runCatching { toServer.close() }

    override fun close() {
        closeInput()
        runCatching { exitCode.get(5, TimeUnit.SECONDS) }
        runCatching { fromServer.close() }
    }

    companion object {
        fun frame(body: String): ByteArray {
            val bytes = body.encodeToByteArray()
            return "Content-Length: ${bytes.size}\r\n\r\n".encodeToByteArray() + bytes
        }

        /** Reads one LSP frame body, or `null` at end of stream. */
        fun readFrame(input: InputStream): String? {
            var contentLength = -1
            val line = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (b == '\n'.code) {
                    val text = line.toString(Charsets.US_ASCII).trimEnd('\r')
                    line.reset()
                    if (text.isEmpty()) break
                    val (name, value) = text.split(":", limit = 2).map { it.trim() }
                    if (name.equals("Content-Length", ignoreCase = true)) contentLength = value.toInt()
                } else {
                    line.write(b)
                }
            }
            require(contentLength >= 0) { "frame without Content-Length" }
            val body = input.readNBytes(contentLength)
            require(body.size == contentLength) { "frame cut short" }
            return body.decodeToString()
        }

        fun docParams(docId: String, extra: MutableMapBuilder.() -> Unit = {}): JsonObject {
            val builder = MutableMapBuilder()
            builder.extra()
            return buildJsonObject {
                put("docId", docId)
                for ((k, v) in builder.values) put(k, v)
            }
        }
    }

    /** Extra request params beside `docId`. */
    class MutableMapBuilder {
        val values = LinkedHashMap<String, JsonElement>()
        fun put(key: String, value: Long) { values[key] = kotlinx.serialization.json.JsonPrimitive(value) }
        fun put(key: String, value: Int) { values[key] = kotlinx.serialization.json.JsonPrimitive(value) }
        fun put(key: String, value: String) { values[key] = kotlinx.serialization.json.JsonPrimitive(value) }
        fun put(key: String, value: Boolean) { values[key] = kotlinx.serialization.json.JsonPrimitive(value) }
    }
}

/** A started, initialized server with [config]; the caller closes it. */
fun startServer(config: ServerConfig = testConfig(), initialize: Boolean = true): LspTestClient {
    val client = LspTestClient(HexanaLanguageServer(config))
    if (initialize) client.initialize().ok()
    return client
}

/** Defaults for tests: idle release off, no hooks, the real registry. */
fun testConfig(
    tabProviders: List<org.jetbrains.hexana.shared.TableTabsProvider> = org.jetbrains.hexana.shared.TableTabsProviderRegistry.providers,
    providerFactory: ProviderFactory = ProviderFactory.DEFAULT,
    idleRelease: IdleReleasePolicy = IdleReleasePolicy.DISABLED,
    testHooks: TestHooks = TestHooks.NONE,
    checkFileOnEachRequest: Boolean = true,
    isProcessAlive: (Long) -> Boolean = { true },
    parentPollMillis: Long = 100,
    onMappingReleased: () -> Unit = {},
): ServerConfig = ServerConfig(
    tabProviders = tabProviders,
    providerFactory = providerFactory,
    idleRelease = idleRelease,
    testHooks = testHooks,
    checkFileOnEachRequest = checkFileOnEachRequest,
    isProcessAlive = isProcessAlive,
    parentPollMillis = parentPollMillis,
    onMappingReleased = onMappingReleased,
)
