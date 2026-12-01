package dev.dockside.device

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class JpegFramesTest {
    private fun jpeg(color: Color, width: Int = 64, height: Int = 128): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply { this.color = color; fillRect(0, 0, width, height); dispose() }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
    }

    private fun near(expected: Int, actual: Int) = assertTrue("$expected vs $actual", kotlin.math.abs(expected - actual) <= 8)

    @Test
    fun `decodes frames into a few reused images, from a reused buffer`() {
        val frames = JpegFrames()
        val red = jpeg(Color.RED)
        val blue = jpeg(Color.BLUE)
        // As the stream does: an 8-byte header in front of the JPEG.
        fun framed(jpeg: ByteArray): Pair<ByteArray, Int> {
            val buffer = frames.buffer(jpeg.size + 8)
            System.arraycopy(jpeg, 0, buffer, 8, jpeg.size)
            return buffer to jpeg.size + 8
        }
        val decoded = (0 until 6).map { i ->
            val (buffer, length) = framed(if (i % 2 == 0) red else blue)
            frames.decode(buffer, 8, length - 8)!!
        }
        assertEquals(64, decoded[0].width)
        assertEquals(128, decoded[0].height)
        // Colours as sent (sampled right after decoding the last two).
        val (r, _) = framed(red)
        val last = frames.decode(r, 8, red.size)!!
        val rgb = Color(last.getRGB(10, 10))
        near(255, rgb.red); near(0, rgb.blue)
        // Three images in turn, then the same ones again.
        assertSame(decoded[0], decoded[3])
        assertSame(decoded[1], decoded[4])
        assertTrue(decoded[0] !== decoded[1] && decoded[1] !== decoded[2])
        // One buffer for every frame.
        assertSame(frames.buffer(red.size + 8), frames.buffer(blue.size + 8))
        frames.dispose()
    }

    @Test
    fun `a new size gets new images, garbage gets null`() {
        val frames = JpegFrames()
        val small = jpeg(Color.GREEN, 32, 32)
        val a = frames.decode(small, 0, small.size)!!
        val big = jpeg(Color.GREEN, 80, 40)
        val b = frames.decode(big, 0, big.size)
        assertNotNull(b)
        assertEquals(80, b!!.width)
        assertTrue(a !== b)
        assertNull(frames.decode(ByteArray(100) { 7 }, 0, 100))
    }
}
