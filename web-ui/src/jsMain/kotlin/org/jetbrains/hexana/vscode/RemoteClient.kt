package org.jetbrains.hexana.vscode

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.js.Promise

/**
 * What a remote document's webview asks of the extension host, which relays it to the Hexana language server.
 * The webview never holds the document: every byte and every table row comes through here.
 */
interface RemoteClient {
    /** Bytes `[offset, offset + length)` of the file, shorter at end of file. Backs `PagedHexBytes`. */
    fun readRange(offset: Long, length: Int): Promise<ByteArray>

    /** The offset of the next (or previous, when [reverse]) occurrence of [pattern] from [from], or `-1`. */
    fun search(pattern: ByteArray, from: Long, reverse: Boolean): Promise<Long>

    /**
     * Sends a `hexana/...` request ([RemoteMethods]) and answers with its `result`. The host adds the document id.
     *
     * @throws RemoteRequestException when the server or the relay answered with an error
     */
    suspend fun request(method: String, params: JsonObject = JsonObject(emptyMap())): JsonElement
}

/** A failed remote request: the server's error `kind` (`tabFailed`, `fileChanged`, `timeout`, ...) and its message. */
class RemoteRequestException(val kind: String, message: String) : Exception(message)

/** The `hexana/...` requests a webview may send; the host relays only these. */
object RemoteMethods {
    const val STRUCTURE: String = "hexana/structure"
    const val TABS: String = "hexana/tabs"
    const val TAB: String = "hexana/tab"
    const val TABLE_ROWS: String = "hexana/tableRows"
}
