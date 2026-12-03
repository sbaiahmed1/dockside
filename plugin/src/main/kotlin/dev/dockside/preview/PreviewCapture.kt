package dev.dockside.preview

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.a11y.AccessibilityService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.Orientation
import dev.dockside.settings.Appearance
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.delay
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Pictures of previews: the preview matrix (one preview under several conditions) and visual
 * regression (every preview compared with saved pictures).
 */
@Service(Service.Level.PROJECT)
class PreviewCapture(private val project: Project) {
    /** A condition of the matrix: what it changes, and how to put it back. */
    data class Shot(val label: String, val image: BufferedImage)

    private val previews get() = PreviewService.getInstance(project)
    private val devices get() = DeviceManager.getInstance(project)

    /** The device screen now, upright, at full resolution. */
    fun screen(): BufferedImage? = devices.session.value?.frames?.value?.let { AccessibilityService.Screenshots.upright(it.image, it.rotation, maxWidth = Int.MAX_VALUE) }

    private suspend fun settle(ms: Long = 1500) = delay(ms)

    /**
     * [preview] as it looks in light and dark mode, at the largest text size, in a narrow (320 pt)
     * layout and in landscape. The device's settings are put back afterwards.
     */
    suspend fun matrix(preview: RegisteredPreview, progress: (String) -> Unit = {}): List<Shot> {
        val settings = DeviceSettingsService.getInstance(project)
        val original = settings.displaySnapshot()
        val shots = mutableListOf<Shot>()
        suspend fun capture(label: String) {
            progress("Capturing $label…")
            // Android recreates the activity on some setting changes: show the preview again.
            previews.show(preview)
            settle()
            screen()?.let { shots += Shot(label, it) }
        }
        var rotated = false
        try {
            settings.setAppearance(Appearance.LIGHT)
            settle()
            capture("Light")
            settings.setAppearance(Appearance.DARK)
            settle()
            capture("Dark")
            settings.restoreDisplay(original.copy(dark = false))
            settings.setLargestTextSize()
            settle(3000)
            capture("Largest text")
            settings.restoreDisplay(original.copy(dark = false))
            settle(3000)
            previews.show(preview)
            previews.setFrame(320)
            settle()
            screen()?.let { shots += Shot("Narrow (320 pt)", it) }
            previews.setFrame(null)
            if (devices.session.value?.capabilities?.rotation == true) {
                rotated = true
                devices.input { it.rotate(Orientation.LANDSCAPE_LEFT) }
                settle(2500)
                capture("Landscape")
                devices.input { it.rotate(Orientation.PORTRAIT) }
                rotated = false
                settle(2000)
            }
        } finally {
            // Also when stopped: the device is put back as it was.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (rotated) runCatching { devices.input { it.rotate(Orientation.PORTRAIT) } }
                runCatching { previews.setFrame(null) }
                runCatching { settings.restoreDisplay(original) }
                settle()
                runCatching { previews.show(preview) }
            }
        }
        return shots
    }

    /** The shots side by side, labelled, each scaled to [height] px. */
    fun grid(shots: List<Shot>, height: Int = 640): BufferedImage {
        val scaled = shots.map { s ->
            val w = (s.image.width * height.toDouble() / s.image.height).toInt().coerceAtLeast(1)
            s.label to BufferedImage(w, height, BufferedImage.TYPE_INT_RGB).also { img ->
                img.createGraphics().apply {
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    drawImage(s.image, 0, 0, w, height, null)
                    dispose()
                }
            }
        }
        val gap = 16
        val label = 28
        val out = BufferedImage(scaled.sumOf { it.second.width } + gap * (scaled.size + 1), height + label + gap * 2, BufferedImage.TYPE_INT_RGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            color = Color(0xF2F3F5)
            fillRect(0, 0, out.width, out.height)
            font = Font(Font.SANS_SERIF, Font.BOLD, 16)
            var x = gap
            for ((name, img) in scaled) {
                color = Color(0x2B2D30)
                drawString(name, x, gap + 18)
                drawImage(img, x, gap + label, null)
                color = Color(0xC9CCD1)
                drawRect(x, gap + label, img.width - 1, img.height - 1)
                x += img.width + gap
            }
            dispose()
        }
        return out
    }

    // ---- Visual regression ----

    /** How a preview compares with its saved picture. */
    /** [problem]: why there is no picture to compare (the screen could not be opened). */
    data class Comparison(val preview: String, val changedShare: Double, val diff: BufferedImage?, val baselineMissing: Boolean = false, val problem: String? = null) {
        val changed: Boolean get() = baselineMissing || problem != null || changedShare > 0.001
    }

    fun baselineDir(): File? {
        val base = project.basePath ?: return null
        val platform = devices.selected.value?.platform?.name?.lowercase() ?: "device"
        return File(base, ".dockside/previews/$platform")
    }

    private fun fileFor(preview: RegisteredPreview): File? {
        val dir = baselineDir() ?: return null
        val name = preview.title.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val where = preview.location?.let { "-" + File(it.file).nameWithoutExtension + "-" + it.line }.orEmpty()
        return File(dir, "$name$where.png")
    }

    /**
     * Shows each preview, captures it (status bar left out: its clock changes) and hands the picture
     * to [each] at once: full-size pictures of many previews are never held together.
     */
    private suspend fun captureEach(list: List<RegisteredPreview>, progress: (String) -> Unit, each: (RegisteredPreview, BufferedImage) -> Unit) {
        for ((i, p) in list.withIndex()) {
            progress("Capturing ${p.title} (${i + 1} of ${list.size})…")
            previews.show(p)
            settle(2000)
            screen()?.let { each(p, withoutStatusBar(it)) }
        }
    }

    /** Saves a picture of every preview [only] (all by default) as the baseline. */
    suspend fun saveBaseline(only: (RegisteredPreview) -> Boolean = { true }, progress: (String) -> Unit = {}): Int {
        var saved = 0
        captureEach(previews.list().filter(only), progress) { p, img ->
            fileFor(p)?.let { f -> f.parentFile.mkdirs(); ImageIO.write(img, "png", f) }
            saved++
        }
        return saved
    }

    /** Captures every preview again and compares each with its baseline (keeping a reduced difference). */
    suspend fun compare(only: (RegisteredPreview) -> Boolean = { true }, progress: (String) -> Unit = {}): List<Comparison> {
        val results = mutableListOf<Comparison>()
        captureEach(previews.list().filter(only), progress) { p, img ->
            val baseline = fileFor(p)?.takeIf { it.isFile }?.let { ImageIO.read(it) }
            results += if (baseline == null) Comparison(p.title, 1.0, null, baselineMissing = true)
            else diff(baseline, img).let { (share, image) -> Comparison(p.title, share, thumbnail(image)) }
        }
        return results
    }

    companion object {
        fun getInstance(project: Project): PreviewCapture = project.service()

        /** [image] scaled down to fit [longSide] (kept for results lists; the full size is on disk). */
        fun thumbnail(image: BufferedImage, longSide: Int = 1000): BufferedImage {
            val scale = longSide.toDouble() / maxOf(image.width, image.height)
            if (scale >= 1) return image
            val w = maxOf(1, (image.width * scale).toInt())
            val h = maxOf(1, (image.height * scale).toInt())
            return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { out ->
                out.createGraphics().apply {
                    setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    drawImage(image, 0, 0, w, h, null)
                    dispose()
                }
            }
        }

        /** The top 7% of the screen (status bar) painted grey, so its clock does not count as a change. */
        fun withoutStatusBar(image: BufferedImage): BufferedImage {
            val copy = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
            copy.createGraphics().apply {
                drawImage(image, 0, 0, null)
                color = Color(0x808080)
                fillRect(0, 0, image.width, (image.height * 0.07).toInt())
                dispose()
            }
            return copy
        }

        /**
         * The share of pixels that differ (by more than a little, to ignore anti-aliasing noise), and
         * the new picture with the changed pixels in red.
         */
        fun diff(before: BufferedImage, after: BufferedImage, tolerance: Int = 24): Pair<Double, BufferedImage> {
            val w = minOf(before.width, after.width)
            val h = minOf(before.height, after.height)
            val out = BufferedImage(after.width, after.height, BufferedImage.TYPE_INT_RGB)
            var changed = 0L
            for (y in 0 until after.height) for (x in 0 until after.width) {
                val a = after.getRGB(x, y)
                val different = x >= w || y >= h || run {
                    val b = before.getRGB(x, y)
                    maxOf(kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)), kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255)), kotlin.math.abs((a and 255) - (b and 255))) > tolerance
                }
                if (different) {
                    changed++
                    out.setRGB(x, y, 0xFF2020)
                } else {
                    // Faded, so the changes stand out.
                    val r = 255 - (255 - ((a shr 16) and 255)) / 3
                    val g = 255 - (255 - ((a shr 8) and 255)) / 3
                    val bl = 255 - (255 - (a and 255)) / 3
                    out.setRGB(x, y, (r shl 16) or (g shl 8) or bl)
                }
            }
            return changed.toDouble() / (after.width.toLong() * after.height) to out
        }
    }
}
