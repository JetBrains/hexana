package org.jetbrains.hexana.lsp.jsonrpc

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A malformed LSP base-protocol frame: missing or invalid `Content-Length`, or a body cut short. */
class LspFramingException(message: String) : IOException(message)

/**
 * LSP base-protocol framing: a `Content-Length` header counted in UTF-8 bytes, `\r\n\r\n`, then the
 * JSON-RPC body.
 */
object LspFraming {
    /** Writes one frame carrying [body] to [output] and flushes it. */
    fun write(output: OutputStream, body: String) {
        val bytes = body.encodeToByteArray()
        output.write("Content-Length: ${bytes.size}\r\n\r\n".encodeToByteArray())
        output.write(bytes)
        output.flush()
    }
}

/** Reads frames from [input] one at a time. */
class LspFrameReader(input: InputStream) {
    private val input: InputStream = if (input is BufferedInputStream) input else BufferedInputStream(input)

    /**
     * The next frame body, or `null` at a clean end of stream between frames.
     * Throws [LspFramingException] for a frame without a valid `Content-Length` header.
     */
    fun read(): String? {
        var contentLength = -1
        var sawAnyByte = false
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (!sawAnyByte) return null
                throw LspFramingException("end of stream inside a frame header")
            }
            sawAnyByte = true
            if (b != '\n'.code) {
                line.write(b)
                continue
            }
            val text = line.toString(Charsets.US_ASCII).trimEnd('\r')
            line.reset()
            if (text.isEmpty()) break
            val colon = text.indexOf(':')
            if (colon < 0) throw LspFramingException("malformed header line: $text")
            val name = text.substring(0, colon).trim()
            if (name.equals("Content-Length", ignoreCase = true)) {
                contentLength = text.substring(colon + 1).trim().toIntOrNull()?.takeIf { it >= 0 }
                    ?: throw LspFramingException("invalid Content-Length: ${text.substring(colon + 1).trim()}")
            }
        }
        if (contentLength < 0) throw LspFramingException("frame without Content-Length")
        val body = input.readNBytes(contentLength)
        if (body.size != contentLength) throw LspFramingException("frame body cut short: ${body.size} of $contentLength bytes")
        return body.decodeToString()
    }
}
