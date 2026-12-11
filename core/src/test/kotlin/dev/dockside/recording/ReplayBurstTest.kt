package dev.dockside.recording

import dev.dockside.core.testContext
import dev.dockside.device.Frame
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayBurstTest {
    private val ctx = testContext("ReplayBurstTest")

    @After
    fun closeContext() = ctx.close()

    private fun frame(color: Color, nanos: Long): Frame {
        val image = BufferedImage(100, 200, BufferedImage.TYPE_3BYTE_BGR)
        image.createGraphics().apply { this.color = color; fillRect(0, 0, 100, 200); dispose() }
        return Frame(image, 1, nanos)
    }

    @Test
    fun `the last frame of a burst is kept when no other frame follows`() {
        val recording = RecordingService.getInstance(ctx)
        val t = 5_000_000_000L
        recording.onFrame(frame(Color.RED, t))
        // 30 ms later, sooner than the replay's interval: the screen the device settles on.
        recording.onFrame(frame(Color.BLUE, t + 30_000_000L))
        assertEquals(1, recording.replayFrames().size)
        // Kept when the replay's interval has passed: waited for, so a slow machine (a CI runner) only makes it later.
        val deadline = System.nanoTime() + 3_000_000_000L
        while (recording.replayFrames().size < 2 && System.nanoTime() < deadline) Thread.sleep(20)
        val frames = recording.replayFrames()
        assertEquals(2, frames.size)
        val last = ImageIO.read(ByteArrayInputStream(frames.last().jpeg))
        val c = Color(last.getRGB(50, 100))
        assertTrue("$c", c.blue > 200 && c.red < 60)
        assertTrue(frames[0].wallMillis <= frames[1].wallMillis)
    }
}
