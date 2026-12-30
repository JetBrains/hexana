package org.jetbrains.hexana.run

import com.google.gson.Gson
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The debug port of a Node.js or Chrome that does not exist: a WebSocket server that answers each request with what
 * [answer] returns for its method and parameters. A plain HTTP request gets the list of targets, as with `/json/list`.
 */
internal class FakeCdpTarget(private val answer: FakeCdpTarget.(method: String, params: Map<*, *>) -> Map<String, Any?>) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val connections = CopyOnWriteArrayList<Socket>()

    /** The connections after the WebSocket handshake. */
    private val debuggers = CopyOnWriteArrayList<Socket>()

    val port: Int get() = server.localPort
    val url: String get() = "ws://127.0.0.1:$port/fake"

    /** The methods of all requests, in order. */
    val requests = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true, name = "fake CDP target") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                connections += socket
                thread(isDaemon = true, name = "fake CDP connection") { runCatching { socket.use(::serve) } }
            }
        }
    }

    /** Sends an event to every connected debugger. */
    fun send(event: String, params: Map<String, Any?> = emptyMap()) = write(mapOf("method" to event, "params" to params))

    override fun close() {
        server.close()
        connections.forEach { runCatching { it.close() } }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream().buffered())
        val headers = generateSequence { readHeaderLine(input) }.takeWhile { it.isNotEmpty() }.toList()
        val key = headers.firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }?.substringAfter(':')?.trim()
        if (key == null) {
            val body = Gson().toJson(listOf(mapOf("type" to "node", "title" to "fake", "url" to "file://", "webSocketDebuggerUrl" to url)))
            val head = "200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: ${body.length}"
            respond(socket.getOutputStream(), head, body)
            return
        }
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + HANDSHAKE_ID).toByteArray()))
        respond(
            socket.getOutputStream(),
            "101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept",
        )
        debuggers += socket
        while (true) {
            val text = readText(input) ?: return
            val message = Gson().fromJson(text, Map::class.java)
            val method = message["method"] as String
            requests += method
            val result = answer(method, message["params"] as? Map<*, *> ?: emptyMap<String, Any?>())
            write(mapOf("id" to (message["id"] as Number).toInt(), "result" to result))
        }
    }

    private fun readHeaderLine(input: DataInputStream): String {
        val line = StringBuilder()
        while (true) {
            when (val byte = input.readByte().toInt()) {
                '\n'.code -> return line.toString().trimEnd('\r')
                else -> line.append(byte.toChar())
            }
        }
    }

    private fun respond(output: OutputStream, head: String, body: String = "") {
        output.write("HTTP/1.1 $head\r\n\r\n$body".toByteArray())
        output.flush()
    }

    /** The next text frame. Null when the debugger closes the connection. */
    private fun readText(input: DataInputStream): String? {
        while (true) {
            val opcode = input.readUnsignedByte() and 0x0f
            val head = input.readUnsignedByte()
            val length = when (val short = head and 0x7f) {
                126 -> input.readUnsignedShort()
                127 -> input.readLong().toInt()
                else -> short
            }
            // Everything a client sends is masked.
            val mask = ByteArray(4).also(input::readFully)
            val payload = ByteArray(length).also(input::readFully)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            when (opcode) {
                TEXT -> return payload.toString(Charsets.UTF_8)
                CLOSE -> return null
            }
        }
    }

    private fun write(message: Map<String, Any?>) {
        val payload = Gson().toJson(message).toByteArray()
        val head = when {
            payload.size < 126 -> byteArrayOf(payload.size.toByte())
            payload.size < 0x10000 -> byteArrayOf(126, (payload.size shr 8).toByte(), payload.size.toByte())
            else -> ByteBuffer.allocate(9).put(127).putLong(payload.size.toLong()).array()
        }
        for (socket in debuggers.filter { !it.isClosed }) {
            synchronized(socket) {
                socket.getOutputStream().write(byteArrayOf((0x80 or TEXT).toByte()) + head + payload)
                socket.getOutputStream().flush()
            }
        }
    }

    private companion object {
        const val HANDSHAKE_ID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val TEXT = 1
        const val CLOSE = 8
    }
}
