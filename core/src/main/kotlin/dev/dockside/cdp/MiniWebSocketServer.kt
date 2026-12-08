package dev.dockside.cdp

import dev.dockside.core.host.docksideLog
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A tiny loopback HTTP + WebSocket server: enough to serve DevTools discovery (`/json`) and
 * text-frame WebSocket sessions to local debuggers. Not a general-purpose server.
 */
class MiniWebSocketServer(
    private val httpHandler: (path: String) -> Pair<Int, String>?,
    /** Whether to take a WebSocket connection, from its path and headers (lower-case names); refused ones get 403. */
    private val accept: (path: String, headers: Map<String, String>) -> Boolean = { _, _ -> true },
    private val onConnect: (Connection) -> Unit,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort
    private val connections = CopyOnWriteArrayList<Connection>()
    @Volatile private var closed = false

    init {
        thread(name = "Dockside DevTools proxy", isDaemon = true) {
            while (!closed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                thread(name = "Dockside DevTools proxy client", isDaemon = true) { handle(socket) }
            }
        }
    }

    class Connection internal constructor(
        private val socket: Socket,
        val path: String,
        private val owner: MiniWebSocketServer,
        /** The upgrade request's headers, names in lower case. */
        val headers: Map<String, String> = emptyMap(),
    ) {
        private val out: OutputStream = socket.getOutputStream()
        @Volatile var onMessage: (String) -> Unit = {}
        @Volatile var onClose: () -> Unit = {}

        fun send(text: String) = sendFrame(0x81, text.toByteArray(Charsets.UTF_8))

        /** One binary message (device frames for the VS Code webview). */
        fun sendBinary(payload: ByteArray) = sendFrame(0x82, payload)

        private fun sendFrame(first: Int, payload: ByteArray) {
            synchronized(out) {
                try {
                    out.write(first)
                    when {
                        payload.size < 126 -> out.write(payload.size)
                        payload.size < 65536 -> { out.write(126); out.write(payload.size shr 8); out.write(payload.size and 0xFF) }
                        else -> { out.write(127); for (i in 7 downTo 0) out.write(((payload.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
                    }
                    out.write(payload)
                    out.flush()
                } catch (_: IOException) {
                    close()
                }
            }
        }

        fun close() {
            if (socket.isClosed) return
            runCatching { synchronized(out) { out.write(byteArrayOf(0x88.toByte(), 0)); out.flush() } }
            runCatching { socket.close() }
            owner.connections.remove(this)
            onClose()
        }

        internal fun readLoop(input: DataInputStream) {
            val message = java.io.ByteArrayOutputStream()
            try {
                while (true) {
                    val b0 = input.readUnsignedByte()
                    val b1 = input.readUnsignedByte()
                    val opcode = b0 and 0x0F
                    val fin = b0 and 0x80 != 0
                    var length = (b1 and 0x7F).toLong()
                    if (length == 126L) length = input.readUnsignedShort().toLong()
                    else if (length == 127L) length = input.readLong()
                    if (length < 0 || length + message.size() > MAX_MESSAGE) throw java.io.IOException("WebSocket message too large: $length")
                    val mask = if (b1 and 0x80 != 0) ByteArray(4).also { input.readFully(it) } else null
                    val data = ByteArray(length.toInt())
                    input.readFully(data)
                    if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                    when (opcode) {
                        0x1, 0x0 -> {
                            message.write(data)
                            if (fin) {
                                val text = message.toString(Charsets.UTF_8)
                                message.reset()
                                onMessage(text)
                            }
                        }
                        0x8 -> break
                        0x9 -> synchronized(out) { out.write(0x8A); out.write(data.size); out.write(data); out.flush() }
                    }
                }
            } catch (_: IOException) {
            } finally {
                close()
            }
        }
    }

    /**
     * Serves requests on one connection until it closes. Connections are kept alive: some debuggers
     * (WebStorm's) fetch `/json` and then upgrade the same connection to a WebSocket.
     */
    private fun handle(socket: Socket) {
        try {
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            while (!socket.isClosed) {
                if (!handleRequest(socket, input)) break
            }
        } catch (e: IOException) {
            docksideLog().debug("Proxy client error", e)
        } finally {
            runCatching { socket.close() }
        }
    }

    /** Handles one request; returns false when the connection is finished. */
    private fun handleRequest(socket: Socket, input: DataInputStream): Boolean {
        run {
            val requestLine = readLine(input)?.takeIf { it.isNotBlank() } ?: return false
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            // Discard any request body.
            headers["content-length"]?.toIntOrNull()?.takeIf { it > 0 }?.let { input.skipNBytes(it.toLong()) }
            val path = requestLine.split(' ').getOrNull(1) ?: "/"
            val key = headers["sec-websocket-key"]
            if (headers["upgrade"].equals("websocket", ignoreCase = true) && key != null) {
                if (!accept(path, headers)) {
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return false
                }
                val acceptKey = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                )
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $acceptKey\r\n\r\n").toByteArray(),
                )
                out.flush()
                val connection = Connection(socket, path, this, headers.toMap())
                connections += connection
                onConnect(connection)
                connection.readLoop(input)
                return false
            }
            val (status, body) = httpHandler(path) ?: (404 to "Not found")
            val bytes = body.toByteArray(Charsets.UTF_8)
            val close = headers["connection"].equals("close", ignoreCase = true)
            val out = socket.getOutputStream()
            out.write(
                ("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\nContent-Type: application/json; charset=UTF-8\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: ${if (close) "close" else "keep-alive"}\r\n\r\n").toByteArray(),
            )
            out.write(bytes)
            out.flush()
            return !close
        }
    }

    private fun readLine(input: DataInputStream): String? {
        val buffer = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (buffer.isEmpty()) null else buffer.toString()
            if (c == '\n'.code) return buffer.toString().trimEnd('\r')
            buffer.append(c.toChar())
            if (buffer.length > 16384) return null
        }
    }

    override fun close() {
        closed = true
        connections.forEach { it.close() }
        runCatching { server.close() }
    }

    private companion object {
        /** One message from a debugger frontend (Chrome DevTools sends small ones). */
        const val MAX_MESSAGE = 64L * 1024 * 1024
    }
}
