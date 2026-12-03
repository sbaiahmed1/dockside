package dev.dockside.preview

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.device.DeviceManager
import dev.dockside.router.RouterService
import dev.dockside.settings.Appearance
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Visits every route of the app (Expo Router file routes) in light and dark mode and captures it; the
 * pictures are kept as a baseline (.dockside/tour/<device>) and later tours are compared with it, so the
 * screens that changed stand out. Routes with parameters ([id]) are left out: they need values.
 */
@Service(Service.Level.PROJECT)
class ScreenTour(private val project: Project) {
    /** [moving]: pixels that changed between two pictures a second apart (animations), left out of comparisons. */
    data class Stop(val route: String, val appearance: Appearance, val image: BufferedImage?, val problem: String? = null, val moving: java.util.BitSet? = null) {
        val label get() = "$route · ${appearance.name.lowercase()}"
    }

    private val router get() = RouterService.getInstance(project)
    private val capture get() = PreviewCapture.getInstance(project)

    /** The routes a tour visits, and those it leaves out (they take parameters). */
    fun plan(): Pair<List<String>, List<String>> = router.routes.value.partition { '[' !in it }

    fun baselineDir(): File? {
        val base = project.basePath ?: return null
        val device = DeviceManager.getInstance(project).selected.value?.name?.replace(Regex("[^A-Za-z0-9._-]"), "_") ?: "device"
        return File(base, ".dockside/tour/$device")
    }

    private fun fileFor(stop: Stop): File? {
        val dir = baselineDir() ?: return null
        val name = stop.route.trim('/').ifEmpty { "index" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dir, "$name-${stop.appearance.name.lowercase()}.png")
    }

    /** Opens [route] and waits until the app shows it (null: it did not get there). */
    private suspend fun visit(route: String): String? {
        router.open(route)
        val arrived = withTimeoutOrNull(10_000) {
            var waited = 0
            while (router.current.value?.display != route) {
                delay(250)
                // Ask again now and then, in case a route change was not reported.
                if (++waited % 8 == 0) router.refresh()
            }
            true
        }
        if (arrived == null) {
            val landed = router.current.value?.display
            return if (landed == null) "could not be opened: the app did not report its route"
            else "the app showed $landed instead (a redirect, or a guard such as Stack.Protected, sends it there; or no navigator shows this route)"
        }
        // Let the screen finish loading and animating.
        delay(1800)
        return null
    }

    /**
     * Captures every route in [appearances]. The device's appearance and the route are put back after.
     * Each stop goes to [each] as soon as it is taken (to be saved or compared), and what [each]
     * returns is kept: without the full-size picture, so a tour of many screens does not hold them all.
     */
    suspend fun run(
        appearances: List<Appearance> = listOf(Appearance.LIGHT, Appearance.DARK),
        progress: (String) -> Unit = {},
        each: (Stop) -> Stop = { it.copy(image = it.image?.let(PreviewCapture::thumbnail)) },
    ): List<Stop> {
        val (routes, _) = plan()
        val settings = DeviceSettingsService.getInstance(project)
        val previews = PreviewService.getInstance(project)
        if (previews.open.value != null) previews.close()
        val original = settings.displaySnapshot()
        val startedOn = router.current.value?.display
        val stops = mutableListOf<Stop>()
        try {
            // Animations off (Reduce Motion; on Android, animation scales of 0), and the app reloaded
            // so the screens mount again without them: moving parts would look like changes.
            progress("Tour: turning animations off…")
            settings.setReduceMotion(true)
            reloadApp()
            for (appearance in appearances) {
                settings.setAppearance(appearance)
                delay(1500)
                for ((i, route) in routes.withIndex()) {
                    progress("Tour: $route, ${appearance.name.lowercase()} (${i + 1} of ${routes.size})…")
                    val problem = visit(route)
                    val image = if (problem == null) capture.screen()?.let(PreviewCapture::withoutStatusBar) else null
                    // A second picture: what moves between the two is animation, not a change.
                    val moving = image?.let {
                        delay(1000)
                        capture.screen()?.let(PreviewCapture::withoutStatusBar)?.let { again -> movingPixels(it, again) }
                    }
                    stops += each(Stop(route, appearance, image, problem ?: if (image == null) "no picture of the device" else null, moving))
                    // A screen that throws leaves React Native's red overlay over every screen after it.
                    runCatching { dev.dockside.runtime.RuntimeBridge.getInstance(project).call("dismissErrorOverlays") }
                }
            }
        } finally {
            // Also when stopped: the device and the app are put back as they were.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { settings.restoreDisplay(original) }
                startedOn?.let { runCatching { router.open(it) } }
            }
        }
        return stops
    }

    /** Reloads the app's JavaScript and waits until it answers again and shows a route. */
    private suspend fun reloadApp() {
        val bridge = dev.dockside.runtime.RuntimeBridge.getInstance(project)
        dev.dockside.project.AppRunner.getInstance(project).reload().join()
        delay(2000)
        withTimeoutOrNull(60_000) {
            while (runCatching { bridge.call("ping") }.getOrNull() != kotlinx.serialization.json.JsonPrimitive("pong")) delay(500)
        }
        // The reloaded app reports routes once asked for them.
        router.refresh()
        delay(2500)
    }

    /** A tour saved as the new baseline: how many pictures were saved. */
    suspend fun saveBaseline(progress: (String) -> Unit = {}): List<Stop> {
        baselineDir()?.let { dir -> dir.deleteRecursively(); dir.mkdirs() }
        // Each picture written as it is taken.
        return run(progress = progress) { stop ->
            val img = stop.image
            val file = fileFor(stop)
            if (img != null && file != null) {
                ImageIO.write(img, "png", file)
                stop.moving?.let { ImageIO.write(maskImage(it, img.width, img.height), "png", maskFile(file)) }
            }
            stop.copy(image = img?.let(PreviewCapture::thumbnail), moving = null)
        }
    }

    /** A tour compared with the baseline: one result per route and appearance. */
    suspend fun compare(progress: (String) -> Unit = {}): List<PreviewCapture.Comparison> {
        // Each picture compared as it is taken; only the (reduced) difference is kept.
        val results = mutableListOf<PreviewCapture.Comparison>()
        run(progress = progress) { stop ->
            results += compareStop(stop)
            stop.copy(image = null, moving = null)
        }
        return results
    }

    private fun compareStop(stop: Stop): PreviewCapture.Comparison {
        val image = stop.image ?: return PreviewCapture.Comparison(stop.label, 1.0, null, problem = stop.problem)
        val baseline = fileFor(stop)?.takeIf { it.isFile }?.let { ImageIO.read(it) }
            ?: return PreviewCapture.Comparison(stop.label, 1.0, null, baselineMissing = true)
        // Left out: what moved now or when the baseline was taken.
        val ignored = java.util.BitSet()
        stop.moving?.let(ignored::or)
        fileFor(stop)?.let(::maskFile)?.takeIf { it.isFile }?.let { ImageIO.read(it) }?.let { ignored.or(maskBits(it)) }
        return diff(baseline, image, ignored).let { (share, diff) -> PreviewCapture.Comparison(stop.label, share, PreviewCapture.thumbnail(diff)) }
    }

    private fun maskFile(picture: File) = File(picture.parentFile, picture.nameWithoutExtension + ".moving.png")

    private fun maskImage(bits: java.util.BitSet, width: Int, height: Int) = BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY).also { img ->
        var i = bits.nextSetBit(0)
        while (i >= 0 && i < width * height) {
            img.setRGB(i % width, i / width, 0xFFFFFF)
            i = bits.nextSetBit(i + 1)
        }
    }

    private fun maskBits(img: BufferedImage) = java.util.BitSet().also { bits ->
        for (y in 0 until img.height) for (x in 0 until img.width) if (img.getRGB(x, y) and 0xFFFFFF != 0) bits.set(y * img.width + x)
    }

    companion object {
        fun getInstance(project: Project): ScreenTour = project.service()

        /**
         * When most routes could not be opened because the app kept showing the same screen (onboarding,
         * sign-in), a sentence saying so; null otherwise.
         */
        fun redirectSummary(problems: List<String>): String? {
            val landed = problems.mapNotNull { Regex("^the app showed (\\S+) instead").find(it)?.groupValues?.get(1) }
            val (screen, count) = landed.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return null
            if (count < 3) return null
            return "$count screens could not be opened: the app kept showing $screen. If it is in onboarding or signed out, finish that first, then run the tour again."
        }

        private fun differs(a: Int, b: Int, tolerance: Int) =
            maxOf(kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)), kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255)), kotlin.math.abs((a and 255) - (b and 255))) > tolerance

        /** The pixels (y * width + x) that differ between two pictures of the same screen, grown by a few pixels. */
        fun movingPixels(first: BufferedImage, second: BufferedImage, tolerance: Int = 24, grow: Int = 3): java.util.BitSet {
            val w = minOf(first.width, second.width)
            val h = minOf(first.height, second.height)
            val bits = java.util.BitSet()
            for (y in 0 until h) for (x in 0 until w) {
                if (!differs(first.getRGB(x, y), second.getRGB(x, y), tolerance)) continue
                for (dy in -grow..grow) for (dx in -grow..grow) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until first.width && ny in 0 until first.height) bits.set(ny * first.width + nx)
                }
            }
            return bits
        }

        /** Like [PreviewCapture.diff], with [ignored] pixels neither counted nor marked. */
        fun diff(before: BufferedImage, after: BufferedImage, ignored: java.util.BitSet, tolerance: Int = 24): Pair<Double, BufferedImage> {
            val (_, marked) = PreviewCapture.diff(before, after, tolerance)
            val w = minOf(before.width, after.width)
            val h = minOf(before.height, after.height)
            var changed = 0L
            var counted = 0L
            for (y in 0 until after.height) for (x in 0 until after.width) {
                val i = y * after.width + x
                if (ignored[i]) {
                    // Shown as it is, faded like the unchanged parts.
                    val a = after.getRGB(x, y)
                    val r = 255 - (255 - ((a shr 16) and 255)) / 3
                    val g = 255 - (255 - ((a shr 8) and 255)) / 3
                    val bl = 255 - (255 - (a and 255)) / 3
                    marked.setRGB(x, y, (r shl 16) or (g shl 8) or bl)
                    continue
                }
                counted++
                if (x >= w || y >= h || differs(before.getRGB(x, y), after.getRGB(x, y), tolerance)) changed++
            }
            return (if (counted == 0L) 0.0 else changed.toDouble() / counted) to marked
        }
    }
}
