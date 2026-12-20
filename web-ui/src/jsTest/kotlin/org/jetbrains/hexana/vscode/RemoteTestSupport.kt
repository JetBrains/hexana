package org.jetbrains.hexana.vscode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.js.Promise

/** A [RemoteClient] the test drives: byte reads answer at once, each `hexana/...` method has a handler or fails. */
internal class FakeRemoteClient : RemoteClient {
    /** The `(offset, length)` of every byte read. */
    val reads = mutableListOf<Pair<Long, Int>>()
    val searches = mutableListOf<Triple<List<Byte>, Long, Boolean>>()

    /** Every `hexana/...` request, in the order it was sent. */
    val requests = mutableListOf<Pair<String, JsonObject>>()
    val handlers = mutableMapOf<String, suspend (JsonObject) -> JsonElement>()

    override fun readRange(offset: Long, length: Int): Promise<ByteArray> {
        reads += offset to length
        return Promise.resolve(ByteArray(length) { (offset + it).toByte() })
    }

    override fun search(pattern: ByteArray, from: Long, reverse: Boolean): Promise<Long> {
        searches += Triple(pattern.toList(), from, reverse)
        return Promise.resolve(1234L)
    }

    override suspend fun request(method: String, params: JsonObject): JsonElement {
        requests += method to params
        val handler = handlers[method] ?: throw RemoteRequestException("internalError", "no handler for $method")
        return handler(params)
    }

    fun methods(): List<String> = requests.map { it.first }

    /** The `placeholderId` of every `hexana/tab` request. */
    fun tabRequests(): List<String> =
        requests.filter { it.first == RemoteMethods.TAB }.map { it.second.getValue("placeholderId").jsonPrimitive.content }

    /** The `from` of every `hexana/tableRows` request. */
    fun rowRequestStarts(): List<Int> =
        requests.filter { it.first == RemoteMethods.TABLE_ROWS }.map { it.second.getValue("from").jsonPrimitive.content.toInt() }

    /** The `count` of every `hexana/tableRows` request. */
    fun rowRequestCounts(): List<Int> =
        requests.filter { it.first == RemoteMethods.TABLE_ROWS }.map { it.second.getValue("count").jsonPrimitive.content.toInt() }
}

/** Answers held back until the test completes them, per key; several calls for one key queue up. */
internal class Gates {
    private val pending = mutableMapOf<String, MutableList<CompletableDeferred<JsonElement>>>()

    suspend fun call(key: String): JsonElement {
        val gate = CompletableDeferred<JsonElement>()
        pending.getOrPut(key) { mutableListOf() }.add(gate)
        return gate.await()
    }

    fun calls(key: String): Int = pending[key]?.size ?: 0

    /** Completes the oldest call for [key] that is still waiting. */
    fun answer(key: String, value: JsonElement) {
        pending.getValue(key).first { !it.isCompleted }.complete(value)
    }

    fun fail(key: String, kind: String, message: String) {
        pending.getValue(key).first { !it.isCompleted }.completeExceptionally(RemoteRequestException(kind, message))
    }
}

internal fun placeholder(
    id: String,
    title: String,
    kind: String = "table",
    priority: String = "High",
    providerIndex: Int = 0,
    indexInProvider: Int = 0,
): JsonObject = buildJsonObject {
    put("id", id)
    put("title", title)
    put("kind", kind)
    put("priority", priority)
    put("providerIndex", providerIndex)
    put("indexInProvider", indexInProvider)
}

internal fun tabsResult(vararg placeholders: JsonObject): JsonObject = buildJsonObject {
    put("placeholders", JsonArray(placeholders.toList()))
}

internal fun tabInfo(
    id: String,
    title: String,
    priority: String = "High",
    providerIndex: Int = 0,
    indexInProvider: Int = 0,
    rowCount: Int = 0,
    subIndex: Int = 0,
): JsonObject = buildJsonObject {
    put("id", id)
    put("title", title)
    put("priority", priority)
    put("providerIndex", providerIndex)
    put("indexInProvider", indexInProvider)
    // Omitted when 0, as the server sends it.
    if (subIndex != 0) put("subIndex", subIndex)
    put("rowCount", rowCount)
}

internal fun tabResult(vararg infos: JsonObject): JsonObject = buildJsonObject { put("tabs", JsonArray(infos.toList())) }

/** The `hexana/tableRows` answer for rows `[from, from + count)` of a table of [rowCount]; row `i` has the text `row<i>`. */
internal fun rowsResult(tabId: String, rowCount: Int, from: Int, count: Int): JsonObject = buildJsonObject {
    put("tabId", tabId)
    put("rowCount", rowCount)
    val rows = (from until minOf(from + count, rowCount)).map { i ->
        buildJsonObject {
            put("cells", JsonArray(listOf(buildJsonObject { put("text", "row$i") })))
            put("filterMask", 0)
        }
    }
    put("rows", JsonArray(rows))
}

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

/** A `hexana/structure` answer: coverage `{kind: "whole"}` or a prefix, with the given `(offset, size, label)` ranges. */
internal fun structureResult(
    parsedPrefix: Long? = null,
    missing: String = "structures",
    vararg ranges: Triple<Long, Long, String>,
): JsonObject = buildJsonObject {
    put(
        "coverage",
        buildJsonObject {
            if (parsedPrefix == null) {
                put("kind", "whole")
            } else {
                put("kind", "prefix")
                put("parsedBytes", parsedPrefix)
                put("missing", missing)
            }
        },
    )
    put(
        "structureRanges",
        JsonArray(
            ranges.map { (offset, size, label) ->
                buildJsonObject {
                    put("offset", offset)
                    put("size", size)
                    put("label", label)
                }
            },
        ),
    )
    put("structureRangesTruncated", false)
}
