package dev.dockside.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.math.abs

class ColorVisionTest {
    private fun channels(rgb: Int) = Triple((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255)
    private fun distance(a: Int, b: Int): Int {
        val (r1, g1, b1) = channels(a)
        val (r2, g2, b2) = channels(b)
        return abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2)
    }

    @Test
    fun `red and green come close for red-green colour blindness, not for tritanopia`() {
        val red = 0xD62728
        val green = 0x2CA02C
        val normal = distance(red, green)
        for (mode in listOf(ColorVision.Mode.PROTANOPIA, ColorVision.Mode.DEUTERANOPIA)) {
            val seen = distance(ColorVision.pixel(red, mode), ColorVision.pixel(green, mode))
            // Hue no longer separates them; protanopes still see red darker.
            assertTrue("$mode: $seen vs $normal", seen < normal * 0.65)
        }
        assertTrue(distance(ColorVision.pixel(red, ColorVision.Mode.TRITANOPIA), ColorVision.pixel(green, ColorVision.Mode.TRITANOPIA)) > normal / 2)
        // White and black stay as they are.
        for (mode in ColorVision.Mode.entries.filter { it != ColorVision.Mode.LOW_VISION }) {
            assertTrue(mode.name, distance(ColorVision.pixel(0xFFFFFF, mode), 0xFFFFFF) <= 6)
            assertEquals(0, ColorVision.pixel(0x000000, mode))
        }
    }

    @Test
    fun `greyscale has no colour and low vision blurs edges`() {
        val (r, g, b) = channels(ColorVision.pixel(0x3366CC, ColorVision.Mode.ACHROMATOPSIA))
        assertTrue(r == g && g == b)
        val image = BufferedImage(120, 120, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply { color = Color.WHITE; fillRect(0, 0, 120, 120); color = Color.BLACK; fillRect(0, 0, 60, 120); dispose() }
        val blurred = ColorVision.apply(image, ColorVision.Mode.LOW_VISION, 120, 120)
        val edge = channels(blurred.getRGB(60, 60)).first
        assertTrue("grey at the edge: $edge", edge in 40..215)
        assertEquals(0, channels(ColorVision.apply(image, ColorVision.Mode.NORMAL, 120, 120).getRGB(59, 60)).first)
    }
}
