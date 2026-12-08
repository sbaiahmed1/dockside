package dev.dockside.preview

import junit.framework.TestCase
import java.awt.Color
import java.awt.image.BufferedImage

class ScreenTourTest : TestCase() {
    private fun picture(spinner: Color, title: Color = Color.BLACK) = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, 100, 100)
            color = spinner
            fillRect(10, 10, 10, 10)
            color = title
            fillRect(40, 60, 30, 5)
            dispose()
        }
    }

    fun testAnimationIsLeftOutAndRealChangesCount() {
        val baseline = picture(Color.RED)
        // The spinner moves between two pictures taken a second apart.
        val moving = ScreenTour.movingPixels(picture(Color.RED), picture(Color.BLUE))
        val (sameShare, _) = ScreenTour.diff(baseline, picture(Color.GREEN), moving)
        assertEquals("only the spinner differs, and it is ignored", 0.0, sameShare)
        val (changedShare, marked) = ScreenTour.diff(baseline, picture(Color.GREEN, title = Color.ORANGE), moving)
        assertTrue("the title's colour change counts: $changedShare", changedShare > 0.01)
        assertEquals(0xFF2020, marked.getRGB(50, 62) and 0xFFFFFF)
        // Without the mask the spinner would count as a change.
        assertTrue(PreviewCapture.diff(baseline, picture(Color.GREEN)).first > 0.0)
    }

    fun testRedirectsToOneScreenAreSummarized() {
        val problems = listOf("/", "/chat", "/library", "/me").map { "the app showed /welcome instead (a redirect…)" } + "no picture of the device"
        val summary = ScreenTour.redirectSummary(problems)
        assertTrue(summary, summary!!.startsWith("4 screens could not be opened: the app kept showing /welcome."))
        assertNull("one or two routes that redirect are not summarized", ScreenTour.redirectSummary(problems.take(2)))
    }
}
