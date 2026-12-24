package dev.dockside.recording

import java.util.Arrays
import kotlin.math.abs

/**
 * When each picture shows in a video. With [shorten], a part in which nothing moves lasts at most [STILL_MICROS]. A
 * blinking cursor does not count as a move.
 */
internal class VideoTime(private val shorten: Boolean) {
    private var last: IntArray? = null
    private var width = 0
    private var writtenMicros = -1L
    private var cutMicros = 0L

    /** The time of the picture [pixels] taken at [micros], or null to leave it out because it is as the one before. */
    fun of(pixels: IntArray, width: Int, micros: Long): Long? {
        if (shorten) {
            if (!moved(pixels, width)) return null
            val before = last
            last = if (before != null && before.size == pixels.size) before.also { pixels.copyInto(it) } else pixels.copyOf()
            this.width = width
        }
        return at(micros)
    }

    /** The time of the video's end, for the last picture to stay until then. */
    fun end(micros: Long): Long = if (shorten && writtenMicros >= 0) minOf(micros, writtenMicros + STILL_MICROS) - cutMicros else micros - cutMicros

    private fun at(micros: Long): Long {
        if (shorten && writtenMicros >= 0) cutMicros += maxOf(0, micros - writtenMicros - STILL_MICROS)
        writtenMicros = micros
        return micros - cutMicros
    }

    private fun moved(now: IntArray, w: Int): Boolean {
        val then = last ?: return true
        if (then.size != now.size || w != width) return true
        val height = now.size / w
        val maxWide = maxOf(2, (w * CURSOR_WIDTH).toInt())
        val maxHigh = maxOf(2, (height * CURSOR_HEIGHT).toInt())
        var left = w
        var right = -1
        var top = -1
        for (y in 0 until height) {
            val start = y * w
            var first = Arrays.mismatch(then, start, start + w, now, start, start + w)
            if (first < 0) continue
            while (first < w && same(then[start + first], now[start + first])) first++
            if (first == w) continue
            var end = w - 1
            while (same(then[start + end], now[start + end])) end--
            if (top < 0) top = y
            left = minOf(left, first)
            right = maxOf(right, end)
            if (right - left >= maxWide || y - top >= maxHigh) return true
        }
        return false
    }

    private fun same(a: Int, b: Int): Boolean =
        a == b || abs((a shr 16 and 255) - (b shr 16 and 255)) <= NOISE && abs((a shr 8 and 255) - (b shr 8 and 255)) <= NOISE && abs((a and 255) - (b and 255)) <= NOISE

    companion object {
        /** A simulator's frames are JPEGs, in which a change blurs what is around it. Left out, a cursor's change is 6 to 8 of 1206 pixels wide; with it, 34. */
        const val NOISE = 16
        const val STILL_MICROS = 1_000_000L
        /** Of the screen's width and height: a text cursor's change, without [NOISE], is smaller. */
        const val CURSOR_WIDTH = 0.015
        const val CURSOR_HEIGHT = 0.05
    }
}
