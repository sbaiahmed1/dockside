package dev.dockside.device.android

import dev.dockside.core.host.DocksideProcess
import dev.dockside.core.host.docksideLog
import dev.dockside.device.ios.SimHelper
import dev.dockside.util.stopOnCancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import javax.imageio.ImageIO

/**
 * The screens of phones on adb, captured once per phone however many projects (IDE windows) show
 * it: each capture costs the phone CPU, and two at once slowed a phone and its app down.
 */
class PhoneScreens(private val scope: CoroutineScope) {
    private val screens = HashMap<String, PhoneScreen>()

    /** The screen of [adb]'s phone, capturing from now until every user [release]d it. */
    fun acquire(adb: Adb): PhoneScreen = synchronized(screens) {
        val screen = screens.getOrPut(adb.serial) { PhoneScreen(adb, scope) }
        if (screen.users++ == 0) screen.start()
        screen
    }

    fun release(screen: PhoneScreen) = synchronized(screens) {
        if (--screen.users == 0) {
            screen.stop()
            screens.remove(screen.serial)
        }
    }

    companion object {
        fun getInstance(): PhoneScreens = DocksideProcess.single { PhoneScreens(DocksideProcess.scope) }
    }
}

/**
 * One phone's screen. Streams H.264 from the phone's hardware encoder (`screenrecord`), decoded by
 * `dockside-sim-helper`; falls back to PNG screenshots (`screencap`, about one a second and costly for
 * the phone) when the video does not start.
 */
class PhoneScreen internal constructor(private val adb: Adb, private val parent: CoroutineScope) {
    internal var users = 0
    val serial: String get() = adb.serial

    private val _images = MutableStateFlow<BufferedImage?>(null)
    val images: StateFlow<BufferedImage?> = _images.asStateFlow()

    private val _problem = MutableStateFlow<String?>(null)
    /** Why the screen cannot be shown (null while it is). */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** "video" or "screenshots", once known. */
    @Volatile var mode: String? = null
        private set

    private var job: Job? = null
    @Volatile private var processes: List<Process> = emptyList()

    internal fun start() {
        job = parent.launch(Dispatchers.IO) { capture() }
    }

    internal fun stop() {
        job?.cancel()
        processes.forEach { it.destroyForcibly() }
    }

    private suspend fun capture() {
        val helper = SimHelper.locate()
        val display = adb.displaySize()
        val sdk = adb.sdkLevel() ?: 0
        if (helper != null && display != null && System.getProperty("dockside.phoneScreenshots") != "true") {
            var empty = 0
            // screenrecord ends on its own (time limit before Android 14, some display changes): start it again.
            while (currentCoroutineContext().isActive && empty < 3) {
                // Cancelled: kill screenrecord and the decoder, which ends the read (on Android 14+ it has no time limit).
                val frames = runCatching { stopOnCancel({ processes.forEach { it.destroyForcibly() } }) { streamVideo(helper, display, sdk) } }
                    // Stopping closes the stream under the reader: not a failure.
                    .onFailure { if (currentCoroutineContext().isActive) docksideLog().info("Phone video failed", it) }.getOrDefault(0)
                if (frames > 0) empty = 0 else empty++
                if (currentCoroutineContext().isActive) delay(if (frames > 0) 100L else 500L)
            }
            if (!currentCoroutineContext().isActive) return
            docksideLog().info("No video from $serial (screenrecord), showing screenshots instead")
        }
        screenshots()
    }

    /** Streams until screenrecord or the helper ends; returns the number of frames shown. */
    private fun streamVideo(helper: File, display: Pair<Int, Int>, sdk: Int): Int {
        val (width, height) = videoSize(display.first, display.second)
        // `--time-limit 0` (no limit) exists from Android 14; earlier the limit is 3 minutes and the stream restarts.
        val limit = if (sdk >= 34) "0" else "180"
        val record = ProcessBuilder(adb.command("exec-out", "screenrecord", "--output-format=h264", "--time-limit", limit,
            "--bit-rate", "6000000", "--size", "${width}x$height", "-"))
            .also { it.environment().putAll(Adb.ENV) }
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        val decode = ProcessBuilder(helper.path, "--decode-h264")
        val started = ProcessBuilder.startPipeline(listOf(record, decode))
        processes = started
        val decoder = started.last()
        Thread { decoder.errorStream.bufferedReader().useLines { lines -> lines.forEach { docksideLog().info(it) } } }.apply { isDaemon = true }.start()
        var frames = 0
        val jpeg = dev.dockside.device.JpegFrames()
        val gate = dev.dockside.device.StreamDemand.Gate()
        val keep = dev.dockside.device.JpegFrames.Kept()
        try {
            val input = DataInputStream(decoder.inputStream.buffered(1 shl 16))
            while (true) {
                val type = input.readUnsignedByte()
                val length = input.readInt()
                val payload = jpeg.buffer(length)
                input.readFully(payload, 0, length)
                if (type != 1) continue
                var image: java.awt.image.BufferedImage? = null
                gate.offer(
                    now = { image = jpeg.decode(payload, 8, length - 8) },
                    later = {
                        val copy = keep.copy(payload, length)
                        ({ jpeg.decode(copy, 8, length - 8)?.let { _images.value = it } })
                    },
                )
                val decoded = image ?: continue
                frames++
                mode = "video"
                _problem.value = null
                _images.value = decoded
            }
        } catch (_: EOFException) {
        } finally {
            jpeg.dispose()
            started.forEach { it.destroyForcibly() }
        }
        return frames
    }

    private suspend fun screenshots() {
        mode = "screenshots"
        var failures = 0
        while (currentCoroutineContext().isActive) {
            val image = adb.screencap()?.let { runCatching { ImageIO.read(it.inputStream()) }.getOrNull() }
            if (image != null) {
                failures = 0
                _problem.value = null
                _images.value = image
            } else if (++failures == 5) {
                _problem.value = "The screen could not be captured (is the phone unlocked and authorised for USB debugging?)"
            }
            delay(150)
        }
    }

    companion object {
        /**
         * The size screenrecord encodes at: the display scaled so its long side is at most 1280 (enough for
         * the panel, and every phone encoder takes it), both sides multiples of 16 as encoders prefer.
         */
        fun videoSize(width: Int, height: Int, longSide: Int = 1280): Pair<Int, Int> {
            val scale = minOf(1.0, longSide.toDouble() / maxOf(width, height))
            fun fit(value: Int) = maxOf(16, (value * scale / 16).toInt() * 16)
            return fit(width) to fit(height)
        }
    }
}
