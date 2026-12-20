package org.jetbrains.hexana.vscode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.js.Promise

/**
 * Decodes the host messages of a document served by the language server: `remote-status`, `load-remote`,
 * `remote-response`, `remote-document-changed`, `remote-server-stopped` and `remote-open-failed`. The result has the
 * given [type] and the matching [RemoteHostEvent] in `remote`.
 *
 * - `remote-status {phase, fileName}`
 * - `load-remote {fileName, filePath, open: {fileSize, format: {label, structureTab}}}`, `fileSize` a JS number
 *   below 2^53; a missing `structureTab` means `false`
 * - `remote-response {requestId, result?, error?: {kind, message}}`; `result` is converted to JSON as it is, so
 *   decimal strings of 64-bit sort keys stay strings
 * - `remote-document-changed {reason}`, `remote-server-stopped {final}`, `remote-open-failed {kind, message}`
 */
internal fun decodeRemoteMessage(type: String, data: dynamic): VscodeMessage {
    val event: RemoteHostEvent = when (type) {
        "remote-status" -> RemoteHostEvent.Status(text(data.phase), text(data.fileName))
        "load-remote" -> {
            val open = data.open
            RemoteHostEvent.Loaded(
                fileName = text(data.fileName),
                filePath = text(data.filePath),
                open = RemoteOpenResult(
                    fileSize = (open?.fileSize as? Number)?.toDouble()?.toLong() ?: 0L,
                    formatLabel = text(open?.format?.label),
                    structureTab = open?.format?.structureTab == true,
                ),
            )
        }
        "remote-response" -> {
            val error = data.error
            RemoteHostEvent.Response(
                requestId = text(data.requestId),
                result = if (data.result === undefined) null else Json.parseToJsonElement(JSON.stringify(data.result)),
                error = if (error == null) null else RemoteError(text(error.kind), text(error.message)),
            )
        }
        "remote-document-changed" -> RemoteHostEvent.DocumentChanged(text(data.reason))
        "remote-server-stopped" -> RemoteHostEvent.ServerStopped(data.final == true)
        "remote-open-failed" -> RemoteHostEvent.OpenFailed(text(data.kind), text(data.message))
        else -> error("Not a language server message: $type")
    }
    return VscodeMessage(type = type, remote = event)
}

/** A string field of a host message, or empty when it is missing. */
private fun text(value: Any?): String = value as? String ?: ""

/** How long a `remote-request` waits for its `remote-response`. */
const val REMOTE_REQUEST_TIMEOUT_MS: Long = 60_000

/**
 * The webview side of the `remote-request` / `remote-response` pairing. Every request completes exactly once:
 * with the first matching response, or with a `timeout` error after [timeoutMs], or with the error of [failAll].
 * A response that comes later, twice, or for an unknown id is ignored.
 *
 * @param post sends `remote-request {requestId, method, params}` to the host; called once per request
 */
class RemoteRequestTracker(
    private val post: (requestId: String, method: String, params: JsonObject) -> Unit,
    private val timeoutMs: Long = REMOTE_REQUEST_TIMEOUT_MS,
) {
    private val pending = mutableMapOf<String, CompletableDeferred<JsonElement>>()
    private var nextId = 0

    /** Requests that have been posted and not completed. */
    val pendingCount: Int
        get() = pending.size

    /**
     * Posts the request under a new unique id and waits for its response. Returns the `result`.
     *
     * @throws RemoteRequestException with the response's error, or with kind `timeout` after [timeoutMs]
     */
    suspend fun request(method: String, params: JsonObject): JsonElement {
        val requestId = "r${++nextId}"
        val answer = CompletableDeferred<JsonElement>()
        pending[requestId] = answer
        try {
            post(requestId, method, params)
            return withTimeoutOrNull(timeoutMs) { answer.await() }
                ?: throw RemoteRequestException("timeout", "$method got no answer within ${timeoutMs / 1000} seconds")
        } finally {
            // Whatever ended the wait (an answer, the timeout, a cancelled caller), a later reply finds nothing.
            pending.remove(requestId)
        }
    }

    /** A `remote-response` arrived. */
    fun onResponse(response: RemoteHostEvent.Response) {
        val answer = pending.remove(response.requestId) ?: return
        val error = response.error
        if (error != null) {
            answer.completeExceptionally(RemoteRequestException(error.kind, error.message))
        } else {
            answer.complete(response.result ?: JsonObject(emptyMap()))
        }
    }

    /** Completes every pending request with an error of [kind], for a reopened or closed document. */
    fun failAll(kind: String, message: String) {
        val all = pending.values.toList()
        pending.clear()
        all.forEach { it.completeExceptionally(RemoteRequestException(kind, message)) }
    }
}

/** Posts `remote-request {requestId, method, params}`; the host adds the document id and relays it. */
internal fun postRemoteRequestToHost(requestId: String, method: String, params: JsonObject) {
    val msg = js("{}")
    msg.type = "remote-request"
    msg.requestId = requestId
    msg.method = method
    msg.params = JSON.parse<Any>(params.toString())
    postRawMessageToHost(msg)
}

/**
 * Posts `editor-timing {event, fileName, epochMs}` for the before/after measurements: `event` is `first-content`
 * when the first hex row has its bytes, `first-table` when the first table tab shows rows. The host writes one
 * timestamped line per message to its output channel.
 */
internal fun postEditorTimingToHost(event: String, fileName: String) {
    val msg = js("{}")
    msg.type = "editor-timing"
    msg.event = event
    msg.fileName = fileName
    msg.epochMs = kotlin.js.Date.now()
    postRawMessageToHost(msg)
}

/** The [RemoteClient] of a webview: bytes through the existing byte messages, the rest through [tracker]. */
internal class VscodeRemoteClient(private val tracker: RemoteRequestTracker) : RemoteClient {
    override fun readRange(offset: Long, length: Int): Promise<ByteArray> = readByteRangeFromHost(offset, length)

    override fun search(pattern: ByteArray, from: Long, reverse: Boolean): Promise<Long> =
        searchFileOnHost(pattern, from, reverse)

    override suspend fun request(method: String, params: JsonObject): JsonElement = tracker.request(method, params)
}
