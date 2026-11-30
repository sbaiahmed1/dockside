package dev.dockside.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage

class MotionDetectorTest {
    private val cols = MotionDetector.COLUMNS

    /** Samples every 0.25 s for 7.5 s; [changing] says which cells differ from the previous sample. */
    private fun samples(changing: (t: Double, cell: Int) -> Boolean): List<Pair<Double, FloatArray>> {
        var grid = FloatArray(cols * MotionDetector.ROWS) { 100f }
        return (0..30).map { i ->
            val t = i * 0.25
            grid = FloatArray(grid.size) { c -> if (i > 0 && changing(t, c)) grid[c] + if (i % 2 == 0) 40f else -40f else grid[c] }
            t to grid
        }
    }

    private fun cell(x: Int, y: Int) = y * cols + x

    @Test
    fun `finds content that keeps moving past five seconds, as one region`() {
        val block = (10..13).flatMap { x -> (20..23).map { y -> cell(x, y) } }.toSet()
        val regions = MotionDetector.movingRegions(samples { _, c -> c in block })
        assertEquals(1, regions.size)
        val r = regions[0]
        assertEquals(10.0 / cols, r.x, 1e-9)
        assertEquals(4.0 / cols, r.width, 1e-9)
        assertEquals(20.0 / MotionDetector.ROWS, r.y, 1e-9)
        assertTrue("seen moving late: ${r.seconds}", r.seconds >= 7.0)
    }

    @Test
    fun `ignores animations that stop within five seconds, the status bar and a text cursor`() {
        val intro = (0..5).map { cell(it, 30) }.toSet()
        val statusBar = (0..23).map { cell(it, 1) }.toSet()
        val cursor = setOf(cell(5, 40), cell(5, 41))
        val regions = MotionDetector.movingRegions(samples { t, c -> (c in intro && t < 3.0) || c in statusBar || c in cursor })
        assertEquals(emptyList<MotionDetector.Region>(), regions)
    }

    @Test
    fun `catches a carousel that advances every three seconds`() {
        val slide = (0..23).flatMap { x -> (10..15).map { y -> cell(x, y) } }.toSet()
        val regions = MotionDetector.movingRegions(samples { t, c -> c in slide && (t == 3.0 || t == 6.0) })
        assertEquals(1, regions.size)
    }

    /** 30 frames a second for 3 s; cells in [block] alternate between [low] and [high] every [period] seconds. */
    private fun flashing(block: Set<Int>, period: Double, low: Float = 20f, high: Float = 250f): List<Pair<Double, FloatArray>> =
        (0..90).map { i ->
            val t = i / 30.0
            val bright = ((t / period).toInt() % 2) == 1
            t to FloatArray(cols * MotionDetector.ROWS) { c -> if (c in block && bright) high else if (c in block) low else 128f }
        }

    @Test
    fun `finds large areas flashing more than three times a second`() {
        val big = (4..15).flatMap { x -> (20..27).map { y -> cell(x, y) } }.toSet() // 96 cells, 8 % of the screen
        // Five flashes a second: a transition every 0.1 s.
        val regions = MotionDetector.flashingRegions(flashing(big, 0.1))
        assertEquals(1, regions.size)
        assertTrue("flashes per second: ${regions[0].seconds}", regions[0].seconds >= 4.5)
        // Two flashes a second is below the threshold.
        assertEquals(0, MotionDetector.flashingRegions(flashing(big, 0.25)).size)
        // A small area flashing fast is under the general flash threshold.
        val small = (4..5).flatMap { x -> (20..21).map { y -> cell(x, y) } }.toSet()
        assertEquals(0, MotionDetector.flashingRegions(flashing(small, 0.1)).size)
        // A faint change (less than 10 % relative luminance) is not a flash.
        assertEquals(0, MotionDetector.flashingRegions(flashing(big, 0.1, low = 120f, high = 130f)).size)
    }

    @Test
    fun `counts only opposite changes as transitions`() {
        val rising = (0..10).map { it * 0.1 to it * 0.09 }
        assertEquals(1, MotionDetector.transitions(rising).size)
        val blinking = (0..10).map { it * 0.1 to if (it % 2 == 0) 0.05 else 0.9 }
        assertEquals(10, MotionDetector.transitions(blinking).size)
    }

    @Test
    fun `spaces samples for the movement check`() {
        val dense = (0..30).map { it / 30.0 to FloatArray(1) }
        assertEquals(listOf(0.0, 0.2, 0.4, 0.6, 0.8, 1.0), MotionDetector.spaced(dense).map { Math.round(it.first * 10) / 10.0 })
    }

    @Test
    fun `averages brightness per cell`() {
        val image = BufferedImage(240, 480, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, 10, 10) // the first cell
            dispose()
        }
        val grid = MotionDetector.grid(image)
        assertEquals(255f, grid[0], 1f)
        assertEquals(0f, grid[1], 1f)
    }
}
