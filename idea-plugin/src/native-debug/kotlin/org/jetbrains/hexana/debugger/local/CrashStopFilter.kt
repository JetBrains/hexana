package org.jetbrains.hexana.debugger.local

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.Logger
import java.io.ByteArrayOutputStream
import java.io.InputStream

private const val LENGTH_HEADER = "Content-Length"

/** The description of the stop with which lldb-dap answers a pause that the user asked for. */
private const val PAUSE_SIGNAL = "signal SIGSTOP"

/**
 * The output of a debug adapter with each stop for the reason `exception` changed: the reason becomes `pause`, and for a
 * crash an `output` event in front of it says `Stopped: ` and what crashed. lldb-dap reports a pause that the user asked
 * for in the same way, with `signal SIGSTOP`: that stop gets no `output` event.
 *
 * For the reason `exception` the platform's DAP client needs a default exception breakpoint, and without one the session
 * hangs. No public API can create it in an open project. With `pause` the session stops at the same place, but the client
 * asks for no exception info: the Variables view has no entry for the exception, and the thread has the icon of a paused
 * thread, not of a failed one. The `description` or `text` of the stop, such as `signal SIGABRT`, would be shown nowhere,
 * so the `output` event puts it into the console.
 *
 * Everything else goes through byte for byte. Headers are read as the client's reader of 2026.2 (lsp4j) reads them: `\r`
 * does not count, other lines are ignored, and after a header without a length the reading goes on. The client of 2026.3
 * has a stricter reader of its own, which closes the connection at such a header. It is handed on, so that reader still
 * gets it. For one reader only.
 */
internal class CrashStopFilter(
    private val source: InputStream,
    private val warn: (String) -> Unit = { Logger.getInstance(CrashStopFilter::class.java).warn(it) },
) : InputStream() {
    /** What was read from [source] and is handed on from [position]. */
    private var chunk = ByteArray(0)
    private var position = 0

    private var warned = false

    override fun read(): Int = when {
        hasChunk() -> chunk[position++].toInt() and 0xff
        else -> source.read()
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!hasChunk()) return source.read(target, offset, length)
        val count = minOf(length, chunk.size - position)
        chunk.copyInto(target, offset, position, position + count)
        position += count
        return count
    }

    override fun close() = source.close()

    /** Reads the next frame if the last one was handed on. `false` at the end of [source]. */
    private fun hasChunk(): Boolean {
        if (position == chunk.size) {
            chunk = nextFrame()
            position = 0
        }
        return position < chunk.size
    }

    /** A whole frame, or what is left of one at the end of [source]. For a crash stop two frames. */
    private fun nextFrame(): ByteArray {
        val header = ByteArrayOutputStream()
        if (!readHeader(header)) return header.toByteArray()
        val length = contentLength(header.toString(Charsets.ISO_8859_1))
        if (length == null) {
            if (!warned) warn("A header of the debug adapter has no valid $LENGTH_HEADER. Further ones are not reported.")
            warned = true
            return header.toByteArray()
        }
        val body = source.readNBytes(length)
        return (if (body.size == length) crashStop(body) else null) ?: (header.toByteArray() + body)
    }

    /**
     * Reads into [header] up to and with the empty line. `false` if [source] ends before it. Byte by byte, to take nothing
     * of what follows.
     */
    private fun readHeader(header: ByteArrayOutputStream): Boolean {
        var lineStarts = false
        while (true) {
            val next = source.read()
            if (next < 0) return false
            header.write(next)
            if (next == '\n'.code) {
                if (lineStarts) return true
                lineStarts = true
            } else if (next != '\r'.code) {
                lineStarts = false
            }
        }
    }

    /** The exact name, and the last line with a number counts. */
    private fun contentLength(header: String): Int? = header.replace("\r", "").split('\n')
        .filter { it.substringBefore(':', "").trim() == LENGTH_HEADER }
        .mapNotNull { it.substringAfter(':').trim().toIntOrNull() }
        .lastOrNull()
        ?.takeIf { it >= 0 }

    /** What to hand on for a stop for the reason `exception`, `null` for every other message. */
    private fun crashStop(body: ByteArray): ByteArray? {
        val text = String(body)
        if ("\"exception\"" !in text) return null
        val message = try {
            JsonParser.parseString(text) as? JsonObject
        } catch (_: JsonParseException) {
            null
        } ?: return null
        if (message["type"].text() != "event" || message["event"].text() != "stopped") return null
        val details = message["body"] as? JsonObject ?: return null
        if (details["reason"].text() != "exception") return null
        details.addProperty("reason", "pause")
        val stop = frame(message)
        val crash = listOf("description", "text").firstNotNullOfOrNull { details[it].text()?.takeIf(String::isNotBlank) }
        return if (crash == null || crash == PAUSE_SIGNAL) stop else frame(consoleOutput(crash)) + stop
    }

    /** The client does not look at the `seq` of an event, and lldb-dap itself may send 0. */
    private fun consoleOutput(line: String): JsonObject = JsonObject().apply {
        addProperty("seq", 0)
        addProperty("type", "event")
        addProperty("event", "output")
        add(
            "body",
            JsonObject().apply {
                addProperty("category", "console")
                addProperty("output", "Stopped: ${line.trimEnd()}\n")
            },
        )
    }

    private fun frame(message: JsonObject): ByteArray {
        val body = message.toString().toByteArray()
        return "$LENGTH_HEADER: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + body
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.asString
}
