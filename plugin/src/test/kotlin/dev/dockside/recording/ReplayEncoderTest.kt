package dev.dockside.recording

import dev.dockside.device.Frame
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayEncoderTest {
    private fun frame(width: Int, height: Int, rotation: Int, top: Color, bottom: Color): Frame {
        val image = BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR)
        image.createGraphics().apply {
            color = top; fillRect(0, 0, width, height / 2)
            color = bottom; fillRect(0, height / 2, width, height - height / 2)
            dispose()
        }
        return Frame(image, 1, System.nanoTime(), rotation)
    }

    private fun near(a: Color, b: Color) = assertTrue("$a vs $b", kotlin.math.abs(a.red - b.red) < 40 && kotlin.math.abs(a.green - b.green) < 40 && kotlin.math.abs(a.blue - b.blue) < 40)

    @Test
    fun `replay frames are upright, scaled to fit, even-sized and small`() {
        val encoder = RecordingService.JpegEncoder(RecordingService.REPLAY_QUALITY)
        // An iPhone frame, as is: scaled so its long side is 1280.
        val portrait = ImageIO.read(ByteArrayInputStream(encoder.encode(frame(1290, 2796, 0, Color.RED, Color.BLUE), 1280)))
        assertEquals(1280, portrait.height)
        assertEquals(590, portrait.width)
        near(Color.RED, Color(portrait.getRGB(295, 100)))
        near(Color.BLUE, Color(portrait.getRGB(295, 1180)))
        // Turned a quarter: landscape, the top half now on the right.
        val turned = ImageIO.read(ByteArrayInputStream(encoder.encode(frame(1290, 2796, 1, Color.RED, Color.BLUE), 1280)))
        assertEquals(1280, turned.width)
        assertEquals(590, turned.height)
        near(Color.RED, Color(turned.getRGB(1180, 295)))
        near(Color.BLUE, Color(turned.getRGB(100, 295)))
        // A small frame is not enlarged.
        val small = ImageIO.read(ByteArrayInputStream(encoder.encode(frame(300, 600, 0, Color.GREEN, Color.GREEN), 1280)))
        assertEquals(300, small.width)
        assertEquals(600, small.height)
    }

    @Test
    fun `thirty seconds of replay fit the budget`() {
        val encoder = RecordingService.JpegEncoder(RecordingService.REPLAY_QUALITY)
        val bytes = encoder.encode(frame(1290, 2796, 0, Color.WHITE, Color.DARK_GRAY), RecordingService.REPLAY_LONG_SIDE).size
        val thirtySeconds = bytes.toLong() * 30 * 1_000_000 / RecordingService.REPLAY_INTERVAL_MICROS
        assertTrue("$thirtySeconds bytes", thirtySeconds < RecordingService.MAX_REPLAY_BYTES)
    }
}
