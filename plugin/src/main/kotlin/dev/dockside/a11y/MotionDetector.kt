package dev.dockside.a11y

import dev.dockside.device.DeviceSession
import kotlinx.coroutines.delay
import java.awt.image.BufferedImage
import kotlin.math.pow

/**
 * Watches the device screen for what moves or flashes on its own: native-driver animations, video,
 * GIFs and carousels change pixels without React knowing. The screen is reduced to a grid of average
 * brightness per sample.
 *
 * - Moving (WCAG 2.2.2): a cell that changes both early and after five seconds.
 * - Flashing (WCAG 2.3.1): a cell whose brightness goes up and down by 10 % or more of relative
 *   luminance more than three times within a second.
 *
 * Adjacent cells form a region.
 */
object MotionDetector {
    const val COLUMNS = 24
    const val ROWS = 48

    /** A region, as fractions of the screen; [seconds] is when it was last seen moving, or for flashes the flashes per second. */
    data class Region(val x: Double, val y: Double, val width: Double, val height: Double, val seconds: Double)

    /** Average brightness (0–255) of each grid cell, sampling every few pixels. */
    fun grid(image: BufferedImage): FloatArray {
        val cells = FloatArray(COLUMNS * ROWS)
        val counts = IntArray(COLUMNS * ROWS)
        val step = maxOf(1, minOf(image.width, image.height) / 160)
        var y = 0
        while (y < image.height) {
            val row = minOf(ROWS - 1, y * ROWS / image.height)
            var x = 0
            while (x < image.width) {
                val rgb = image.getRGB(x, y)
                val luminance = 0.299f * ((rgb shr 16) and 0xff) + 0.587f * ((rgb shr 8) and 0xff) + 0.114f * (rgb and 0xff)
                val cell = row * COLUMNS + minOf(COLUMNS - 1, x * COLUMNS / image.width)
                cells[cell] += luminance
                counts[cell]++
                x += step
            }
            y += step
        }
        for (i in cells.indices) if (counts[i] > 0) cells[i] /= counts[i]
        return cells
    }

    /** The samples at least [spacing] seconds apart (movement is judged on a steady pace). */
    fun spaced(samples: List<Pair<Double, FloatArray>>, spacing: Double = 0.2): List<Pair<Double, FloatArray>> {
        val out = mutableListOf<Pair<Double, FloatArray>>()
        for (s in samples) if (out.isEmpty() || s.first - out.last().first >= spacing - 1e-9) out += s
        return out
    }

    /**
     * Regions whose cells changed before [earlyEnd] and again after [lateStart] seconds. The top band
     * (status bar clock) is left out, and regions smaller than [minCells] (a text cursor) are dropped.
     */
    fun movingRegions(
        samples: List<Pair<Double, FloatArray>>,
        threshold: Float = 6f,
        earlyEnd: Double = 4.5,
        lateStart: Double = 5.0,
        topExclude: Double = 0.065,
        minCells: Int = 3,
    ): List<Region> {
        if (samples.size < 2) return emptyList()
        val first = DoubleArray(COLUMNS * ROWS) { Double.NaN }
        val last = DoubleArray(COLUMNS * ROWS) { Double.NaN }
        for (i in 1 until samples.size) {
            val (t, now) = samples[i]
            val before = samples[i - 1].second
            for (c in now.indices) {
                if (kotlin.math.abs(now[c] - before[c]) <= threshold) continue
                if (first[c].isNaN()) first[c] = t
                last[c] = t
            }
        }
        val topRows = kotlin.math.ceil(topExclude * ROWS).toInt()
        val moving = BooleanArray(COLUMNS * ROWS) { c ->
            c / COLUMNS >= topRows && !first[c].isNaN() && first[c] <= earlyEnd && last[c] >= lateStart
        }
        return regions(moving, minCells) { cells -> cells.maxOf { last[it] } }
    }

    /** WCAG's relative luminance (0–1) of a grid brightness, taken as an sRGB grey. */
    private fun relative(v: Float): Double {
        val s = v / 255.0
        return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }

    /**
     * Transitions of one cell: changes of at least 10 % relative luminance, each the opposite way of
     * the one before, where the darker side is below 0.80 (WCAG's flash definition). Times in seconds.
     */
    fun transitions(series: List<Pair<Double, Double>>): List<Double> {
        val out = mutableListOf<Double>()
        if (series.isEmpty()) return out
        var low = series[0].second
        var high = series[0].second
        var direction = 0 // +1 after a rise (tracking the peak), -1 after a fall (tracking the trough)
        for ((t, l) in series) {
            when (direction) {
                0 -> {
                    low = minOf(low, l); high = maxOf(high, l)
                    if (l - low >= 0.1 && low < 0.8) { out += t; direction = 1; high = l }
                    else if (high - l >= 0.1 && l < 0.8) { out += t; direction = -1; low = l }
                }
                1 -> if (l > high) high = l else if (high - l >= 0.1 && l < 0.8) { out += t; direction = -1; low = l }
                else -> if (l < low) low = l else if (l - low >= 0.1 && low < 0.8) { out += t; direction = 1; high = l }
            }
        }
        return out
    }

    /** The most transitions within any one second. */
    private fun busiestSecond(times: List<Double>): Int {
        var best = 0
        var start = 0
        for (end in times.indices) {
            while (times[end] - times[start] > 1.0) start++
            best = maxOf(best, end - start + 1)
        }
        return best
    }

    /**
     * Regions that flash more than three times within a second (a flash is a pair of opposite
     * transitions, so seven or more transitions). Regions smaller than [minArea] of the screen are
     * dropped: WCAG's general flash threshold is about a quarter of a 10° field of view, roughly
     * 2.5 % of a phone screen held at reading distance. The samples must keep every frame the device
     * sends (a stream that only sends changed frames still sends every flash).
     */
    fun flashingRegions(
        samples: List<Pair<Double, FloatArray>>,
        minArea: Double = 0.025,
        topExclude: Double = 0.065,
    ): List<Region> {
        if (samples.size < 2) return emptyList()
        val topRows = kotlin.math.ceil(topExclude * ROWS).toInt()
        val rate = DoubleArray(COLUMNS * ROWS)
        val flashing = BooleanArray(COLUMNS * ROWS) { c ->
            if (c / COLUMNS < topRows) return@BooleanArray false
            val busiest = busiestSecond(transitions(samples.map { (t, g) -> t to relative(g[c]) }))
            rate[c] = busiest / 2.0
            busiest >= 7
        }
        val minCells = maxOf(1, kotlin.math.ceil(minArea * COLUMNS * ROWS).toInt())
        return regions(flashing, minCells) { cells -> cells.maxOf { rate[it] } }
    }

    /** 4-connected groups of marked cells, of at least [minCells], with a value per group. */
    private fun regions(marked: BooleanArray, minCells: Int, value: (List<Int>) -> Double): List<Region> {
        val seen = BooleanArray(marked.size)
        val regions = mutableListOf<Region>()
        for (start in marked.indices) {
            if (!marked[start] || seen[start]) continue
            val stack = ArrayDeque(listOf(start))
            seen[start] = true
            var (minX, minY, maxX, maxY) = listOf(COLUMNS, ROWS, -1, -1)
            val cells = mutableListOf<Int>()
            while (stack.isNotEmpty()) {
                val c = stack.removeLast()
                val cx = c % COLUMNS
                val cy = c / COLUMNS
                cells += c
                minX = minOf(minX, cx); maxX = maxOf(maxX, cx); minY = minOf(minY, cy); maxY = maxOf(maxY, cy)
                for ((nx, ny) in listOf(cx - 1 to cy, cx + 1 to cy, cx to cy - 1, cx to cy + 1)) {
                    if (nx !in 0 until COLUMNS || ny !in 0 until ROWS) continue
                    val n = ny * COLUMNS + nx
                    if (marked[n] && !seen[n]) {
                        seen[n] = true
                        stack.addLast(n)
                    }
                }
            }
            if (cells.size < minCells) continue
            regions += Region(
                minX.toDouble() / COLUMNS, minY.toDouble() / ROWS,
                (maxX - minX + 1).toDouble() / COLUMNS, (maxY - minY + 1).toDouble() / ROWS, value(cells),
            )
        }
        return regions.sortedByDescending { it.width * it.height }.take(10)
    }

    /** What the screen did while it was watched. [flashing] is null when the device is not streamed (screenshots polled too slowly to see flashes). */
    data class Watch(val moving: List<Region>, val flashing: List<Region>?, val framesPerSecond: Double)

    /** Watches the device screen for [seconds], keeping every new frame. */
    suspend fun watch(session: DeviceSession, seconds: Double = 7.5): Watch {
        // Every frame, even with the device window hidden.
        val demand = dev.dockside.device.StreamDemand.fullRate()
        try { return watchFrames(session, seconds) } finally { demand.dispose() }
    }

    private suspend fun watchFrames(session: DeviceSession, seconds: Double): Watch {
        val samples = mutableListOf<Pair<Double, FloatArray>>()
        val start = System.nanoTime()
        var lastSeq = -1L
        var lastGrid: FloatArray? = null
        var frames = 0
        while (true) {
            val t = (System.nanoTime() - start) / 1e9
            if (t > seconds) break
            val frame = session.frames.value
            val fresh = frame != null && frame.seq != lastSeq
            val grid = if (fresh) {
                lastSeq = frame!!.seq
                frames++
                runCatching { grid(frame.image) }.getOrNull()
            } else {
                lastGrid
            }
            // A screen that does not change sends no new frames: the last one still holds.
            if (grid != null && (fresh || samples.isEmpty() || t - samples.last().first >= 0.2)) {
                samples += t to grid
                lastGrid = grid
            }
            delay(15)
        }
        val streamed = session.capabilities.interactive
        return Watch(movingRegions(spaced(samples)), if (streamed) flashingRegions(samples) else null, frames / seconds)
    }
}
