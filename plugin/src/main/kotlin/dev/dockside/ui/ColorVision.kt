package dev.dockside.ui

import java.awt.RenderingHints
import java.awt.image.BufferedImage

/**
 * How the device screen looks to people who see colour differently or see less sharply: the
 * colour-blindness simulations of Machado, Oliveira and Fernandes (2009) at full severity, greyscale
 * (no colour vision) and a blur (low vision). Applied to the frames the device panel paints.
 */
object ColorVision {
    enum class Mode(val label: String, val description: String) {
        NORMAL("Normal Vision", "Show the screen as it is"),
        PROTANOPIA("Protanopia", "No red cones (about 1% of men): red looks dark and is confused with green"),
        DEUTERANOPIA("Deuteranopia", "No green cones (about 1% of men): red and green are confused"),
        TRITANOPIA("Tritanopia", "No blue cones (rare): blue and green, yellow and pink are confused"),
        ACHROMATOPSIA("Greyscale", "No colour vision: only lightness differs"),
        LOW_VISION("Blurred (Low Vision)", "Reduced sharpness: small text and thin lines become hard to read"),
    }

    private val MATRICES = mapOf(
        Mode.PROTANOPIA to doubleArrayOf(0.152286, 1.052583, -0.204868, 0.114503, 0.786281, 0.099216, -0.003882, -0.048116, 1.051998),
        Mode.DEUTERANOPIA to doubleArrayOf(0.367322, 0.860646, -0.227968, 0.280085, 0.672501, 0.047413, -0.011820, 0.042940, 0.968881),
        Mode.TRITANOPIA to doubleArrayOf(1.255528, -0.076749, -0.178779, -0.078411, 0.930809, 0.147602, 0.004733, 0.691367, 0.303900),
        Mode.ACHROMATOPSIA to doubleArrayOf(0.2126, 0.7152, 0.0722, 0.2126, 0.7152, 0.0722, 0.2126, 0.7152, 0.0722),
    )

    /** One pixel (0xRRGGBB) as seen in [mode]. */
    fun pixel(rgb: Int, mode: Mode): Int {
        val m = MATRICES[mode] ?: return rgb and 0xFFFFFF
        val r = (rgb shr 16) and 255
        val g = (rgb shr 8) and 255
        val b = rgb and 255
        fun c(v: Double) = v.toInt().coerceIn(0, 255)
        return (c(m[0] * r + m[1] * g + m[2] * b) shl 16) or (c(m[3] * r + m[4] * g + m[5] * b) shl 8) or c(m[6] * r + m[7] * g + m[8] * b)
    }

    /**
     * [source] as seen in [mode], at [width]×[height] (the size it is painted at, so the work does not
     * depend on the device's resolution).
     */
    fun apply(source: BufferedImage, mode: Mode, width: Int, height: Int): BufferedImage {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (mode == Mode.LOW_VISION) {
            // Down to about a sixth and back up, smoothly: roughly what 6/36 (20/120) acuity loses.
            // Halving step by step averages neighbouring pixels (one big step would skip them and
            // turn text into dots).
            var small = scaled(source, w, h)
            while (small.width > w / 6 && small.width > 2) small = scaled(small, (small.width / 2).coerceAtLeast(1), (small.height / 2).coerceAtLeast(1))
            return scaled(small, w, h)
        }
        val out = scaled(source, w, h)
        if (mode == Mode.NORMAL) return out
        val pixels = out.getRGB(0, 0, w, h, null, 0, w)
        for (i in pixels.indices) pixels[i] = pixel(pixels[i], mode)
        out.setRGB(0, 0, w, h, pixels, 0, w)
        return out
    }

    private fun scaled(source: BufferedImage, w: Int, h: Int): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(source, 0, 0, w, h, null)
            dispose()
        }
        return out
    }
}
