package dev.dockside.daemon.rpc

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * JSON-RPC messages framed as the Language Server Protocol frames them: `Content-Length: <bytes>\r\n\r\n`
 * then the UTF-8 JSON. Other headers (Content-Type) are read and ignored.
 */
class MessageReader(private val input: InputStream) {
    /** The next message, or null when the stream ended between messages. */
    fun read(): String? {
        var length = -1
        while (true) {
            val line = readHeaderLine() ?: return if (length < 0) null else throw EOFException("stream ended in headers")
            if (line.isEmpty()) {
                if (length < 0) throw FramingException("message without Content-Length")
                break
            }
            val colon = line.indexOf(':')
            if (colon < 0) throw FramingException("malformed header: $line")
            if (line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                length = line.substring(colon + 1).trim().toIntOrNull()?.takeIf { it in 0..MAX_MESSAGE }
                    ?: throw FramingException("bad Content-Length: $line")
            }
        }
        val body = input.readNBytes(length)
        if (body.size < length) throw EOFException("stream ended in a message")
        return body.toString(Charsets.UTF_8)
    }

    /** A header line without its CRLF; null at the end of the stream before any byte of it. */
    private fun readHeaderLine(): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (line.isEmpty()) null else throw EOFException("stream ended in a header")
            if (c == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(c.toChar())
            if (line.length > 8192) throw FramingException("header line too long")
        }
    }

    companion object {
        /** Larger messages are refused (frames go through the frame socket, bodies through their own requests). */
        const val MAX_MESSAGE = 64 * 1024 * 1024
    }
}

class FramingException(message: String) : IOException(message)

class MessageWriter(private val output: OutputStream) {
    fun write(json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        synchronized(this) {
            output.write("Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }
}
