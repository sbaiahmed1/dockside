package dev.dockside.daemon

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue

/**
 * An in-memory pipe for tests: what [output] is given, [input] reads, until [output] is closed. Unlike
 * java.io.PipedInputStream it is not tied to the thread that wrote last: the daemon writes from coroutine pool
 * threads, which may end between two writes, and a piped stream then fails with "Pipe broken".
 */
class TestPipe {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    /** Put by close(); empty writes are never put, so it cannot be mistaken for data. */
    private val end = ByteArray(0)

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) chunks.put(b.copyOfRange(off, off + len))
        }
        override fun close() = chunks.put(end)
    }

    val input: InputStream = object : InputStream() {
        private var current: ByteArray? = null
        private var position = 0

        /** The chunk being read, waiting for one if none is left; null once the output is closed. */
        private fun ready(): ByteArray? {
            var chunk = current
            while (chunk !== end && (chunk == null || position >= chunk.size)) {
                chunk = chunks.take()
                current = chunk
                position = 0
            }
            return if (chunk === end) null else chunk
        }

        override fun read(): Int {
            val chunk = ready() ?: return -1
            return chunk[position++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val chunk = ready() ?: return -1
            val n = minOf(len, chunk.size - position)
            System.arraycopy(chunk, position, b, off, n)
            position += n
            return n
        }

        override fun available(): Int = current?.let { if (it === end) 0 else it.size - position } ?: 0
    }
}
