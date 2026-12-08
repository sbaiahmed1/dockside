package dev.dockside.runtime

import dev.dockside.core.host.DocksideProcess
import dev.dockside.core.host.docksideLog
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * A direct channel between the injected runtime and the IDE: a small WebSocket server on the
 * loopback interface that the runtime connects to (`ws://127.0.0.1:<port>/?key=<key>`), the key
 * saying which app bridge the connection belongs to. A message over it takes a few milliseconds,
 * where a CDP evaluation or binding call through Metro's inspector proxy takes tens, or hundreds on
 * an idle app. Android reaches it through `adb reverse`; a simulator shares the Mac's loopback.
 *
 * Only what React Native's WebSocket client sends is handled: text frames, ping and close.
 */
class RuntimeSockets : AutoCloseable {
    /** One open connection; [send] may be called from any thread. */
    class Connection internal constructor(private val socket: Socket) {
        private val out: OutputStream = socket.getOutputStream()

        fun send(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            synchronized(out) { writeFrame(out, 0x1, bytes) }
        }

        fun close() = runCatching { socket.close() }.let { }

        val open: Boolean get() = !socket.isClosed
    }

    class Listener(val onOpen: (Connection) -> Unit, val onText: (String) -> Unit, val onClose: () -> Unit)

    private val listeners = ConcurrentHashMap<String, Listener>()
    /**
     * The same port each time when it is free, so a device's port forward to it (`adb reverse`) is
     * reused rather than a new one left behind by each IDE session that ended without cleaning up.
     * Another port when it is taken (a second IDE).
     */
    private val server: ServerSocket = runCatching { ServerSocket(PREFERRED_PORT, 16, InetAddress.getLoopbackAddress()) }
        .getOrElse { ServerSocket(0, 16, InetAddress.getLoopbackAddress()) }

    val port: Int get() = server.localPort

    init {
        Thread({ acceptLoop() }, "Dockside runtime socket").apply { isDaemon = true }.start()
    }

    /** Waits for the runtime to connect with [key]. */
    fun expect(key: String, listener: Listener) {
        listeners[key] = listener
    }

    fun forget(key: String) {
        listeners.remove(key)
    }

    private fun acceptLoop() {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: continue
            Thread({ serve(socket) }, "Dockside runtime socket connection").apply { isDaemon = true }.start()
        }
    }

    private fun serve(socket: Socket) {
        var listener: Listener? = null
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val request = readHead(input) ?: return socket.close()
            val key = Regex("""[?&]key=([A-Za-z0-9-]+)""").find(request.path)?.groupValues?.get(1)
            listener = key?.let { listeners[it] }
            val accept = request.headers["sec-websocket-key"]
            if (listener == null || accept == null) {
                socket.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                socket.close()
                return
            }
            val digest = MessageDigest.getInstance("SHA-1").digest((accept + GUID).toByteArray())
            val response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(digest)}\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(response.toByteArray())
            out.flush()
            val connection = Connection(socket)
            listener.onOpen(connection)
            var message = java.io.ByteArrayOutputStream()
            while (true) {
                val frame = readFrame(input)
                when (frame.opcode) {
                    0x0, 0x1, 0x2 -> {
                        if (message.size() + frame.payload.size > MAX_TOTAL_MESSAGE) throw java.io.IOException("Runtime socket message over ${MAX_TOTAL_MESSAGE / 1024 / 1024} MB")
                        message.write(frame.payload)
                        if (frame.fin) {
                            val text = message.toString(Charsets.UTF_8)
                            // A large message's buffer is not kept for the rest of the connection.
                            if (message.size() > 1024 * 1024) message = java.io.ByteArrayOutputStream() else message.reset()
                            runCatching { listener.onText(text) }.onFailure { docksideLog().info("Runtime socket message failed", it) }
                        }
                    }
                    0x8 -> {
                        synchronized(out) { runCatching { writeFrame(out, 0x8, ByteArray(0)) } }
                        break
                    }
                    0x9 -> synchronized(out) { writeFrame(out, 0xA, frame.payload) }
                    else -> {}
                }
            }
        } catch (_: EOFException) {
        } catch (_: java.net.SocketException) {
        } catch (e: Exception) {
            docksideLog().info("Runtime socket failed", e)
        } finally {
            runCatching { socket.close() }
            listener?.let { runCatching { it.onClose() } }
        }
    }

    private class Head(val path: String, val headers: Map<String, String>)

    private fun readHead(input: InputStream): Head? {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val text = line.toString().trimEnd('\r')
                line.setLength(0)
                if (text.isEmpty()) break
                lines += text
                if (lines.size > 100) return null
            } else {
                line.append(b.toChar())
                if (line.length > 8192) return null
            }
        }
        val parts = lines.firstOrNull()?.split(" ") ?: return null
        if (parts.size < 2 || parts[0] != "GET") return null
        val headers = lines.drop(1).mapNotNull { h ->
            val i = h.indexOf(':')
            if (i <= 0) null else h.substring(0, i).trim().lowercase() to h.substring(i + 1).trim()
        }.toMap()
        return Head(parts[1], headers)
    }

    private class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): Frame {
        val b0 = readByte(input)
        val b1 = readByte(input)
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) length = ((readByte(input) shl 8) or readByte(input)).toLong()
        else if (length == 127L) {
            length = 0
            repeat(8) { length = (length shl 8) or readByte(input).toLong() }
        }
        if (length > MAX_MESSAGE) throw java.io.IOException("Runtime socket frame too large: $length")
        val mask = if (b1 and 0x80 != 0) ByteArray(4).also { readFully(input, it) } else null
        val payload = ByteArray(length.toInt())
        readFully(input, payload)
        if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return Frame(b0 and 0x80 != 0, b0 and 0x0F, payload)
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var read = 0
        while (read < into.size) {
            val n = input.read(into, read, into.size - read)
            if (n < 0) throw EOFException()
            read += n
        }
    }

    override fun close() {
        runCatching { server.close() }
    }

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_MESSAGE = 16L * 1024 * 1024
        /** One message, however many frames it comes in (the connection closes past it; calls go over CDP then). */
        private const val MAX_TOTAL_MESSAGE = 16L * 1024 * 1024
        const val PREFERRED_PORT = 47821

        internal fun writeFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
            val head = java.io.ByteArrayOutputStream(10)
            head.write(0x80 or opcode)
            when {
                payload.size < 126 -> head.write(payload.size)
                payload.size < 65536 -> {
                    head.write(126)
                    head.write(payload.size shr 8)
                    head.write(payload.size and 0xFF)
                }
                else -> {
                    head.write(127)
                    for (shift in 56 downTo 0 step 8) head.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
                }
            }
            out.write(head.toByteArray())
            out.write(payload)
            out.flush()
        }

        /** The one of this process: the app finds it at a fixed port, whichever project runs it. */
        fun getInstance(): RuntimeSockets = DocksideProcess.single { RuntimeSockets() }
    }
}
