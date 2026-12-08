package dev.dockside.device

import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.ImageInputStreamImpl

/**
 * Decodes a stream of JPEG frames without allocating per frame: each frame is decoded into one of
 * a few reused images ([ImageRing]), read straight from the received bytes. `ImageIO.read` made a
 * new full-size image per frame (4–14 MB, at up to 60 frames a second), and by default buffered its
 * input through a temporary file.
 *
 * A frame handed out stays valid while the next two are decoded (a ring of three), long enough for
 * the screen to paint it. Not thread-safe: one decoder per stream.
 */
class JpegFrames {
    private val reader: ImageReader? = ImageIO.getImageReadersByFormatName("jpeg").asSequence().firstOrNull()
    /** What frames are handed out as: INT_RGB, the type Swing paints fastest. */
    private val ring = ImageRing()

    /**
     * Where the reader decodes to: bytes in R, G, B order, the order the reader produces them in, so
     * it copies whole rows. Into the usual BGR image it went pixel by pixel, allocating as much as a
     * frame each time; but this type paints several times slower, hence the copy into [ring].
     */
    private var scratch: BufferedImage? = null

    /** Reused buffer for the received bytes (see [buffer]). */
    private var bytes = ByteArray(0)

    /** A buffer of at least [size] bytes, reused from frame to frame (shrunk after an unusually large frame). */
    fun buffer(size: Int): ByteArray {
        if (bytes.size < size || bytes.size > size * 4 && bytes.size > SHRINK_ABOVE) bytes = ByteArray(size)
        return bytes
    }

    /** The JPEG in [data] (from [offset], [length] bytes) as an image, or null when it does not decode. */
    fun decode(data: ByteArray, offset: Int, length: Int): BufferedImage? {
        val reader = reader ?: return fallback(data, offset, length)
        val input = ByteArrayImageInputStream(data, offset, length)
        return try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            val decoded = scratch?.takeIf { it.width == width && it.height == height } ?: rgbBytes(width, height).also { scratch = it }
            reader.read(0, reader.defaultReadParam.apply { destination = decoded })
            val frame = ring.next(width, height)
            val src = (decoded.raster.dataBuffer as java.awt.image.DataBufferByte).data
            val pixels = (frame.raster.dataBuffer as java.awt.image.DataBufferInt).data
            var s = 0
            for (i in 0 until width * height) {
                pixels[i] = ((src[s].toInt() and 0xFF) shl 16) or ((src[s + 1].toInt() and 0xFF) shl 8) or (src[s + 2].toInt() and 0xFF)
                s += 3
            }
            frame
        } catch (e: Exception) {
            // An unusual JPEG (grayscale, CMYK): decoded the ordinary way.
            fallback(data, offset, length)
        } finally {
            reader.setInput(null)
            input.close()
        }
    }

    fun dispose() {
        reader?.dispose()
        scratch = null
        bytes = ByteArray(0)
    }

    /** One reused copy of a frame's bytes, for a frame kept to be decoded later (see StreamDemand.Gate). */
    class Kept {
        private var bytes = ByteArray(0)

        fun copy(from: ByteArray, length: Int): ByteArray {
            if (bytes.size < length) bytes = ByteArray(length)
            System.arraycopy(from, 0, bytes, 0, length)
            return bytes
        }
    }

    private fun rgbBytes(width: Int, height: Int): BufferedImage {
        val model = java.awt.image.ComponentColorModel(
            java.awt.color.ColorSpace.getInstance(java.awt.color.ColorSpace.CS_sRGB), false, false,
            java.awt.Transparency.OPAQUE, java.awt.image.DataBuffer.TYPE_BYTE,
        )
        val raster = java.awt.image.Raster.createInterleavedRaster(java.awt.image.DataBuffer.TYPE_BYTE, width, height, width * 3, 3, intArrayOf(0, 1, 2), null)
        return BufferedImage(model, raster, false, null)
    }

    private fun fallback(data: ByteArray, offset: Int, length: Int): BufferedImage? =
        runCatching { ImageIO.read(ByteArrayImageInputStream(data, offset, length)) }.getOrNull()

    /** An image input stream over part of a byte array: no copy, no cache. */
    private class ByteArrayImageInputStream(private val data: ByteArray, private val start: Int, private val length: Int) : ImageInputStreamImpl() {
        override fun read(): Int {
            checkClosed()
            if (streamPos >= length) return -1
            bitOffset = 0
            return data[start + (streamPos++).toInt()].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkClosed()
            if (len == 0) return 0
            val left = length - streamPos
            if (left <= 0) return -1
            val n = minOf(len.toLong(), left).toInt()
            System.arraycopy(data, start + streamPos.toInt(), b, off, n)
            streamPos += n
            bitOffset = 0
            return n
        }

        override fun length(): Long = length.toLong()
    }

    companion object {
        /**
         * Sessions that receive JPEG frames (the iOS simulator) keep a copy in [Frame.jpeg]. Off in the plugin,
         * which only paints the decoded image; the daemon turns it on to send frames on without encoding them again.
         */
        @Volatile
        var keepEncoded: Boolean = false

        private const val SHRINK_ABOVE = 4 * 1024 * 1024
    }
}
