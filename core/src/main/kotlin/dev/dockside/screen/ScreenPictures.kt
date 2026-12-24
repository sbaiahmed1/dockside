package dev.dockside.screen

import dev.dockside.a11y.AccessibilityService
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.android.AndroidDeviceProvider
import dev.dockside.device.ios.Devicectl
import dev.dockside.inspector.NormalizedRect
import dev.dockside.preview.ScreenTour
import java.awt.BasicStroke
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.BitSet
import java.util.UUID
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Pictures of the device's screen kept under a name in the project (`.dockside/screens/<device>/<name>.png`), and
 * the screen compared with one of them later: did anything besides the heading change?
 */
class ScreenPictures(private val ctx: DocksideContext) {
    /** Why there is nothing to compare. */
    class Unusable(message: String) : Exception(message)

    /**
     * What changed: the [share] of the picture, [regions] as fractions of the screen, the largest first, and [marked],
     * the screen now with these outlined. [moving]: the share that moved by itself, which was left out. [bar]: the
     * share of the height, at the top, that was left out as the status bar, 0 when more changed there than one does.
     * [texts]: what happened to the texts, null when they were not saved with the picture or cannot be read.
     */
    class Comparison(val share: Double, val regions: List<NormalizedRect>, val marked: BufferedImage, val moving: Double, val saved: File, val bar: Double, val texts: List<String>?)

    /** The screen, upright and at the device's own size; replaced in tests. */
    internal var capture: suspend () -> BufferedImage = {
        val session = DeviceManager.getInstance(ctx).session.value ?: throw Unusable("No device is running.")
        val frame = session.captureFull() ?: session.frames.value ?: throw Unusable("There is no picture of ${session.device.name} yet.")
        AccessibilityService.Screenshots.upright(frame.image, frame.rotation, maxWidth = Int.MAX_VALUE)
    }

    /** The device that is shown; replaced in tests. */
    internal var device: () -> DeviceDescriptor? = { DeviceManager.getInstance(ctx).let { it.session.value?.device ?: it.selected.value } }

    /**
     * By the device's name: a simulator has another id on every Mac, and the pictures are the project's. Two phones
     * of one model have the same name though, and are not the same screen.
     */
    private fun folder(device: DeviceDescriptor?): File? = ctx.root?.path?.let { root ->
        val own = device != null && (Devicectl.isPhysical(device) || device.id.startsWith(AndroidDeviceProvider.PHONE))
        val name = device?.name ?: "device"
        val plain = plain(name)
        val suffix = if (own) "-" + short(device!!.id) else if (plain != name.trim().replace(' ', '_')) "-" + short(name) else ""
        File(root, ".dockside/screens/$plain$suffix")
    }

    /** A few characters that tell [text] from another. */
    private fun short(text: String) = digest(text).take(8)

    private fun plain(name: String) = name.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun file(name: String, device: DeviceDescriptor?): File {
        val plain = plain(name)
        // "home/cart" is not "home_cart".
        return File(folder(device) ?: throw Unusable("No project is open."), (if (plain == name.trim()) plain else "$plain-${short(name.trim())}") + ".png")
    }

    /** The names there are for [device]. */
    fun names(device: DeviceDescriptor? = device()): List<String> = folder(device)?.listFiles { f -> f.isFile && f.name.endsWith(".png") }?.map { it.nameWithoutExtension }?.sorted().orEmpty()

    /** Keeps the screen as [name], replacing the one before; returns its file and whether there was one. */
    suspend fun save(name: String): Pair<File, Boolean> = withContext(Dispatchers.IO) {
        val device = device()
        val file = file(name, device)
        val first = elements()
        val (picture, moving) = still(device)
        val replaced = file.isFile
        val mask = if (moving.isEmpty) null else png(ScreenTour.maskImage(moving, picture.width, picture.height))
        // Only when it was the same before and after the picture, so that the two belong together.
        val told = elements()?.takeIf { same(first, it, moving, picture) }?.let { json.encodeToString(it).toByteArray() }
        replace(file, png(picture), listOf(mask(file) to mask, texts(file) to told))
        ctx.editors.written(file.path)
        file to replaced
    }

    suspend fun compare(name: String): Comparison = withContext(Dispatchers.IO) {
        val device = device()
        val file = file(name, device)
        val before = file.takeIf { it.isFile }?.let { ImageIO.read(it) } ?: throw Unusable("No picture is saved as $name for ${device?.name ?: "this device"}." +
            names(device).let { if (it.isEmpty()) "" else " There are: ${it.joinToString()}." })
        val old = texts(file).takeIf { it.isFile }?.let { runCatching { json.decodeFromString<List<ScreenTextItem>>(it.readText()) }.getOrNull() }
        val first = if (old == null) null else elements()
        val (now, ignored) = still(device)
        if (before.width != now.width || before.height != now.height) throw Unusable(
            "$name was saved at ${before.width}x${before.height}, and the screen is ${now.width}x${now.height} now: turn the device back, or save it again.")
        val movesNow = ignored.clone() as BitSet
        val movedThen = mask(file).takeIf { it.isFile }?.let { ImageIO.read(it) }?.let(ScreenTour::maskBits) ?: BitSet()
        ignored.or(movedThen)
        val new = if (old == null) null else elements()?.takeIf { same(first, it, movesNow, now) }
        val moving = ignored.cardinality().toDouble() / (now.width.toLong() * now.height)
        val top = statusBar(device, now)
        val rows = (now.height * top).toInt()
        // A clock and a battery are little of it. An app that fills the screen, or has another colour there, is not.
        val bar = if (changedIn(before, now, ignored, rows) <= BAR_CHANGES) top else 0.0
        if (bar > 0) ignored.set(0, rows * now.width)
        val (share, regions) = changes(before, now, ignored)
        Comparison(share, regions, outlined(now, regions), moving, file, bar,
            if (old == null || new == null) null else TextChanges.describe(old, new, regions, bar, { changedIn(before, now, ignored, it) },
                { moves(it, movedThen, now) }, { moves(it, movesNow, now) }))
    }

    private suspend fun elements(): List<ScreenTextItem>? =
        withTimeoutOrNull(ScreenReader.FIRST_READ_MS) { ScreenReader.getInstance(ctx).read() }?.let(TextChanges::items)

    /** Whether a text changes by itself, like a clock: some of its pixels are in [bits]. */
    private fun moves(item: ScreenTextItem, bits: BitSet, picture: BufferedImage) = share(bits, item.frame, picture.width, picture.height) > MOVES_FROM

    /** Whether two reads tell the same, apart from what changes by itself. */
    private fun same(a: List<ScreenTextItem>?, b: List<ScreenTextItem>, moving: BitSet, picture: BufferedImage): Boolean =
        a?.filterNot { moves(it, moving, picture) } == b.filterNot { moves(it, moving, picture) }

    /** The screen of [on], and what differs from it a moment later: a spinner or a video is no change. */
    private suspend fun still(on: DeviceDescriptor?): Pair<BufferedImage, BitSet> {
        val first = capture()
        delay(MOVES_WITHIN_MS)
        val second = capture()
        if (device()?.id != on?.id) throw Unusable("Another device was selected meanwhile: try again.")
        if (first.width != second.width || first.height != second.height) throw Unusable("The device is turning: try again when it stands still.")
        val bar = (second.height * statusBar(on, second)).toInt()
        // The clock may well turn between the two.
        return second to ScreenTour.movingPixels(first, second).also { it.clear(0, bar * second.width) }
    }

    private fun png(image: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

    /**
     * Writes [picture] to [file], and what belongs to it to [others], where null is none. All is written beside them
     * first, so that a full disk leaves the old picture as it was. Should putting it in place fail halfway there is no
     * picture, rather than one with another one's mask.
     */
    private fun replace(file: File, picture: ByteArray, others: List<Pair<File, ByteArray?>>) {
        val written = mutableListOf<Pair<Path, Path>>()
        fun beside(target: File, bytes: ByteArray) {
            Files.createDirectories(target.parentFile.toPath())
            val new = File(target.parentFile, ".${UUID.randomUUID()}.tmp").toPath()
            written += new to target.toPath()
            Files.write(new, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        }
        var begun = false
        try {
            for ((target, bytes) in others) if (bytes != null) beside(target, bytes)
            beside(file, picture)
            for ((target, bytes) in others) if (bytes == null && Files.deleteIfExists(target.toPath())) begun = true
            for ((new, target) in written) { Files.move(new, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); begun = true }
        } catch (e: Exception) {
            if (begun) runCatching { Files.deleteIfExists(file.toPath()) }
            throw e
        } finally {
            for ((new, _) in written) runCatching { Files.deleteIfExists(new) }
        }
    }

    /** In a folder of its own, so that no picture can have its name. */
    private fun mask(picture: File) = File(picture.parentFile, "$MOVING/${picture.name}")

    private fun texts(picture: File) = File(picture.parentFile, "texts/${picture.nameWithoutExtension}.json")

    companion object : ServiceKey<ScreenPictures>(::ScreenPictures) {
        /** Where outlined pictures go: made by this program for its user alone, and gone when it ends. */
        private val results: File by lazy { Files.createTempDirectory("dockside-compare-").toFile().also { it.deleteOnExit() } }

        /** The file for the outlined result of comparing with [saved], which the next one replaces. */
        fun resultOf(saved: File): File = File(results, digest(saved.path).take(32) + ".png").also { it.deleteOnExit() }

        private fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        private const val MOVING = "moving"
        private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
        private const val MOVES_WITHIN_MS = 700L
        /** Less than between white and the light grey of a card, more than the noise of a compressed picture. */
        private const val TOLERANCE = 10
        /** The screen is looked at in squares of this share of its width. */
        private const val CELLS = 40
        /** Fewer pixels than this in a square are noise. */
        private const val LEAST = 4
        private const val GROW = 1
        /** How much of the status bar may change for it to be only that. */
        private const val BAR_CHANGES = 0.08
        /** The share of a text's pixels that move by themselves, from which it does too. */
        private const val MOVES_FROM = 0.01

        private fun share(bits: BitSet, r: NormalizedRect, width: Int, height: Int): Double {
            val (left, right) = (r.x * width).toInt().coerceIn(0, width) to ((r.x + r.width) * width).toInt().coerceIn(0, width)
            val (top, bottom) = (r.y * height).toInt().coerceIn(0, height) to ((r.y + r.height) * height).toInt().coerceIn(0, height)
            if (right <= left || bottom <= top) return 0.0
            return (top until bottom).sumOf { y -> bits.get(y * width + left, y * width + right).cardinality() }.toDouble() / ((right - left).toLong() * (bottom - top))
        }

        /** The share of the screen's height that the status bar takes, whose clock is no change. A phone on its side has none on iOS. */
        fun statusBar(device: DeviceDescriptor?, picture: BufferedImage): Double {
            val wide = picture.width > picture.height
            val tablet = maxOf(picture.width, picture.height).toDouble() / minOf(picture.width, picture.height) < 1.6
            return when {
                device?.platform == DevicePlatform.ANDROID -> if (wide) 0.07 else 0.05
                tablet -> 0.03
                else -> if (wide) 0.0 else 0.07
            }
        }

        private fun differs(a: Int, b: Int) = a != b &&
            maxOf(kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)), kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255)), kotlin.math.abs((a and 255) - (b and 255))) > TOLERANCE

        /** Whether more than noise differs in [place]. */
        private fun changedIn(before: BufferedImage, now: BufferedImage, ignored: BitSet, place: NormalizedRect): Boolean {
            val (left, right) = (place.x * now.width).toInt().coerceIn(0, now.width) to ((place.x + place.width) * now.width).toInt().coerceIn(0, now.width)
            val (top, bottom) = (place.y * now.height).toInt().coerceIn(0, now.height) to ((place.y + place.height) * now.height).toInt().coerceIn(0, now.height)
            var changed = 0
            for (y in top until bottom) for (x in left until right)
                if (!ignored[y * now.width + x] && differs(before.getRGB(x, y), now.getRGB(x, y)) && ++changed >= LEAST) return true
            return false
        }

        /** The share of the first [rows] of pixels that differ. */
        private fun changedIn(before: BufferedImage, now: BufferedImage, ignored: BitSet, rows: Int): Double {
            if (rows == 0) return 0.0
            var changed = 0
            for (y in 0 until rows) for (x in 0 until now.width) if (!ignored[y * now.width + x] && differs(before.getRGB(x, y), now.getRGB(x, y))) changed++
            return changed.toDouble() / (rows * now.width)
        }

        /** The share of the pixels outside [ignored] that differ, and the boxes around them. */
        fun changes(before: BufferedImage, now: BufferedImage, ignored: BitSet): Pair<Double, List<NormalizedRect>> {
            val (w, h) = now.width to now.height
            val cell = maxOf(1, w / CELLS)
            val columns = (w + cell - 1) / cell
            val rows = (h + cell - 1) / cell
            class Box(var left: Int = Int.MAX_VALUE, var top: Int = Int.MAX_VALUE, var right: Int = -1, var bottom: Int = -1, var count: Int = 0) {
                fun add(x: Int, y: Int) { left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x); bottom = maxOf(bottom, y); count++ }
                fun add(b: Box) { left = minOf(left, b.left); top = minOf(top, b.top); right = maxOf(right, b.right); bottom = maxOf(bottom, b.bottom); count += b.count }
            }
            val cells = arrayOfNulls<Box>(columns * rows)
            for (y in 0 until h) for (x in 0 until w) {
                if (ignored[y * w + x] || !differs(before.getRGB(x, y), now.getRGB(x, y))) continue
                val i = (y / cell) * columns + x / cell
                (cells[i] ?: Box().also { cells[i] = it }).add(x, y)
            }
            for (i in cells.indices) if ((cells[i]?.count ?: 0) < LEAST) cells[i] = null
            val regions = mutableListOf<Box>()
            for (start in cells.indices) {
                if (cells[start] == null) continue
                val region = Box()
                val left = ArrayDeque(listOf(start))
                while (left.isNotEmpty()) {
                    val i = left.removeLast()
                    val box = cells[i] ?: continue
                    cells[i] = null
                    region.add(box)
                    val (row, column) = i / columns to i % columns
                    for (r in row - 1 - GROW..row + 1 + GROW) for (c in column - 1 - GROW..column + 1 + GROW)
                        if (r in 0 until rows && c in 0 until columns && cells[r * columns + c] != null) left += r * columns + c
                }
                regions += region
            }
            val counted = (w.toLong() * h - ignored.cardinality()).coerceAtLeast(1)
            return regions.sumOf { it.count }.toDouble() / counted to regions.map {
                NormalizedRect(it.left.toDouble() / w, it.top.toDouble() / h, (it.right - it.left + 1).toDouble() / w, (it.bottom - it.top + 1).toDouble() / h)
            }.sortedByDescending { it.width * it.height }
        }

        private fun outlined(picture: BufferedImage, regions: List<NormalizedRect>): BufferedImage =
            BufferedImage(picture.width, picture.height, BufferedImage.TYPE_INT_RGB).also { out ->
                out.createGraphics().apply {
                    drawImage(picture, 0, 0, null)
                    color = Color(0xFF2020)
                    val line = maxOf(2, picture.width / 200)
                    stroke = BasicStroke(line.toFloat())
                    for (r in regions) drawRect((r.x * picture.width).toInt() - line, (r.y * picture.height).toInt() - line, (r.width * picture.width).toInt() + 2 * line, (r.height * picture.height).toInt() + 2 * line)
                    dispose()
                }
            }
    }
}
