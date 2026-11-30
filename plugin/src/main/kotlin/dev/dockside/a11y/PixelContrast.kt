package dev.dockside.a11y

import dev.dockside.inspector.NormalizedRect
import java.awt.image.BufferedImage
import kotlin.math.pow

/**
 * Contrast measured on the screen: for text drawn over images or translucent backgrounds, whose
 * style does not say what is behind it. The text's colour is known; the pixels of its frame are
 * the glyphs (close to that colour, with their anti-aliased edges) and the background around them.
 * The glyphs cover well under half of a text's frame, so the ratio at the 45th percentile (sorted
 * from the lowest) is the background where it is closest to the text: what a reader struggles with.
 */
object PixelContrast {
    /** A text to measure: [frame] as fractions of the screen, [color] its RGB. */
    data class Candidate(val frame: NormalizedRect, val color: Int, val needed: Double)

    /** The contrast of [c] against the screen [image] (upright), or null when the frame is too small to measure. */
    fun measure(image: BufferedImage, c: Candidate): Double? {
        val x0 = (c.frame.x * image.width).toInt().coerceIn(0, image.width - 1)
        val y0 = (c.frame.y * image.height).toInt().coerceIn(0, image.height - 1)
        val x1 = ((c.frame.x + c.frame.width) * image.width).toInt().coerceIn(x0 + 1, image.width)
        val y1 = ((c.frame.y + c.frame.height) * image.height).toInt().coerceIn(y0 + 1, image.height)
        if (x1 - x0 < 4 || y1 - y0 < 4) return null
        val text = luminance(c.color)
        // At most ~4000 samples per text.
        val step = maxOf(1, kotlin.math.sqrt(((x1 - x0) * (y1 - y0)) / 4000.0).toInt())
        val ratios = ArrayList<Double>()
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                ratios += ratio(text, luminance(image.getRGB(x, y)))
                x += step
            }
            y += step
        }
        if (ratios.size < 16) return null
        ratios.sort()
        return ratios[(ratios.size * 0.45).toInt()]
    }

    fun ratio(a: Double, b: Double): Double = (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)

    fun luminance(rgb: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel((rgb shr 16) and 255) + 0.7152 * channel((rgb shr 8) and 255) + 0.0722 * channel(rgb and 255)
    }
}
