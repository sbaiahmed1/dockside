package dev.dockside.recording

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DeviceManager
import dev.dockside.device.Frame
import dev.dockside.device.ios.SimHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Screenshots, recordings and instant replays of the device screen, made from the frames the
 * preview already receives. Videos are encoded to H.264 MP4 by the bundled helper (AVFoundation).
 *
 * The instant replay keeps the last 30 seconds within [MAX_REPLAY_BYTES]: 10 frames a second, at
 * most [REPLAY_LONG_SIDE] pixels on the long side, each turned upright, scaled and converted in one
 * draw into a reused image and encoded by a reused writer. An explicit recording looks at the screen
 * 15 times a second, full size. Both show the fingers on the screen. The replay is dropped when the device changes and when the project closes.
 */
class RecordingService(private val ctx: DocksideContext) : AutoCloseable {
    private val scope: CoroutineScope get() = ctx.scope

    internal class Encoded(val timestampMicros: Long, val jpeg: ByteArray, val wallMillis: Long = System.currentTimeMillis())

    /** A frame of the instant replay: when it was shown (wall clock, ms) and the picture as JPEG. */
    class ReplayFrame(val wallMillis: Long, val jpeg: ByteArray)

    private val replay = ArrayDeque<Encoded>()
    private var replayBytes = 0L

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()
    private var recorder: Process? = null
    private var recorderOut: DataOutputStream? = null
    private var recordingFile: File? = null
    /** A recording gets every frame, even with the device window hidden. */
    private var recordingDemand: AutoCloseable? = null
    private var recordingSize: AutoCloseable? = null
    private var recordingJob: Job? = null
    private val fingers = Fingers()
    private var lastFrameMicros = 0L
    private var trailing: Pair<Frame, Long>? = null
    private var trailingJob: Job? = null

    // Before init, which starts the frame collector that uses them.
    private val replayEncoder = JpegEncoder(REPLAY_QUALITY)
    private val recordingEncoder = JpegEncoder(RECORDING_QUALITY)

    /** The replay keeps frames up to [REPLAY_LONG_SIDE], whatever the panel's size. */
    private val replayFrameSize = DeviceManager.getInstance(ctx).requestLongSide(REPLAY_LONG_SIDE)

    init {
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch(Dispatchers.Default) {
            var first = true
            DeviceManager.getInstance(ctx).session
                .flatMapLatest { session ->
                    // Another device: its replay starts afresh. Not on the first value, the device when this service
                    // starts: nothing is kept yet, and this collector may start after frames were already kept.
                    if (!first) clearReplay()
                    first = false
                    session?.frames ?: flowOf(null)
                }
                .filterNotNull()
                .conflate()
                .collect(::onFrame)
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch(Dispatchers.Default) {
            DeviceManager.getInstance(ctx).session.collectLatest { session ->
                fingers.clear()
                session?.touches?.onEach(fingers::on)?.collectLatest {
                    if (!ctx.settings.state.showTouchesInRecordings) return@collectLatest
                    // A device sends no frame while its screen stays the same: the fingers need their own.
                    do {
                        val shown = fingers.opacity() > 0
                        session.frames.value?.let { onFrame(Frame(it.image, it.seq, System.nanoTime(), it.rotation)) }
                        delay(REPLAY_INTERVAL_MICROS / 1000)
                    } while (shown)
                }
            }
        }
    }

    internal fun onFrame(frame: Frame) {
        val micros = frame.timestampNanos / 1000
        val arrived = System.currentTimeMillis()
        synchronized(replayEncoder) {
            if (micros - lastFrameMicros < REPLAY_INTERVAL_MICROS) {
                // Too soon: kept as the burst's last frame, stored after the interval unless a newer one is. A device that
                // sends a frame only when its screen changes (the iOS simulator) would otherwise lose the screen it settles on.
                trailing = frame to arrived
                if (trailingJob?.isActive != true) trailingJob = scope.launch(Dispatchers.Default) {
                    delay(REPLAY_INTERVAL_MICROS / 1000)
                    synchronized(replayEncoder) {
                        val (last, at) = trailing ?: return@launch
                        trailing = null
                        keepReplayFrame(last, at)
                    }
                }
                return
            }
            trailing = null
            keepReplayFrame(frame, arrived)
        }
    }

    /** Encodes [frame] into the replay (under the encoder's lock: the encoder and its buffer are reused). */
    private fun keepReplayFrame(frame: Frame, wallMillis: Long) {
        val micros = frame.timestampNanos / 1000
        if (micros <= lastFrameMicros) return
        lastFrameMicros = micros
        val jpeg = runCatching { replayEncoder.encode(frame, REPLAY_LONG_SIDE, shownFingers()) }.getOrNull() ?: return
        synchronized(replay) {
            replay.addLast(Encoded(micros, jpeg, wallMillis))
            replayBytes += jpeg.size
            while (replay.isNotEmpty() && (micros - replay.first().timestampMicros > REPLAY_MICROS || replayBytes > MAX_REPLAY_BYTES)) {
                replayBytes -= replay.removeFirst().jpeg.size
            }
        }
    }

    private fun shownFingers(): Fingers? = fingers.takeIf { ctx.settings.state.showTouchesInRecordings }

    /** The instant replay's frames (the last 30 seconds), oldest first. */
    fun replayFrames(): List<ReplayFrame> = synchronized(replay) { replay.map { ReplayFrame(it.wallMillis, it.jpeg) } }

    /** Forgets the instant replay (another device, the project closing, memory running low). */
    fun clearReplay() {
        synchronized(replayEncoder) {
            trailing = null
            lastFrameMicros = 0L
        }
        synchronized(replay) {
            replay.clear()
            replayBytes = 0
        }
    }

    /** The replay's size in bytes (for tests). */
    val replaySize: Long get() = synchronized(replay) { replayBytes }

    /**
     * Encodes frames upright, scaled to fit [longSide], as JPEG: the turn, the scaling and the
     * conversion to RGB are one draw into a reused image, and the writer and its buffer are reused.
     */
    internal class JpegEncoder(private val quality: Float) {
        private var canvas: BufferedImage? = null
        /** The canvas as R, G, B bytes: what the JPEG writer reads row by row without copies (from INT_RGB it allocated twice the frame). */
        private var rgb: BufferedImage? = null
        private val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        private val buffer = ByteArrayOutputStream(256 * 1024)

        @Synchronized
        fun encode(frame: Frame, longSide: Int, fingers: Fingers? = null): ByteArray {
            draw(frame, longSide, fingers)
            return compress()
        }

        /** Draws [frame] upright with the [fingers]: the picture that [compress] encodes, valid until the next one. */
        @Synchronized
        fun draw(frame: Frame, longSide: Int, fingers: Fingers? = null): BufferedImage {
            val turns = Math.floorMod(frame.rotation, 4)
            val src = frame.image
            val uprightW = if (turns % 2 == 0) src.width else src.height
            val uprightH = if (turns % 2 == 0) src.height else src.width
            val scale = minOf(1.0, longSide.toDouble() / maxOf(uprightW, uprightH))
            // Even sizes: H.264 needs them.
            val w = maxOf(2, (uprightW * scale).toInt() and 1.inv())
            val h = maxOf(2, (uprightH * scale).toInt() and 1.inv())
            val out = canvas?.takeIf { it.width == w && it.height == h } ?: BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { canvas = it }
            val g = out.createGraphics()
            try {
                g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.translate(w / 2.0, h / 2.0)
                g.rotate(Math.toRadians(90.0 * turns))
                val dw = if (turns % 2 == 0) w else h
                val dh = if (turns % 2 == 0) h else w
                g.drawImage(src, -dw / 2, -dh / 2, dw, dh, null)
                g.transform = java.awt.geom.AffineTransform()
                fingers?.draw(g, w, h)
            } finally {
                g.dispose()
            }
            return out
        }

        /** The picture last drawn, as JPEG. */
        @Synchronized
        fun compress(): ByteArray {
            val out = canvas ?: error("Nothing was drawn.")
            val w = out.width
            val h = out.height
            val bytes = rgb?.takeIf { it.width == w && it.height == h } ?: rgbBytes(w, h).also { rgb = it }
            val pixels = (out.raster.dataBuffer as java.awt.image.DataBufferInt).data
            val dst = (bytes.raster.dataBuffer as java.awt.image.DataBufferByte).data
            var d = 0
            for (p in pixels) {
                dst[d] = (p shr 16).toByte()
                dst[d + 1] = (p shr 8).toByte()
                dst[d + 2] = p.toByte()
                d += 3
            }
            buffer.reset()
            javax.imageio.stream.MemoryCacheImageOutputStream(buffer).use { stream ->
                writer.output = stream
                val params = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = quality
                }
                writer.write(null, IIOImage(bytes, null, null), params)
            }
            writer.output = null
            return buffer.toByteArray()
        }

        private fun rgbBytes(width: Int, height: Int): BufferedImage {
            val model = java.awt.image.ComponentColorModel(
                java.awt.color.ColorSpace.getInstance(java.awt.color.ColorSpace.CS_sRGB), false, false,
                java.awt.Transparency.OPAQUE, java.awt.image.DataBuffer.TYPE_BYTE,
            )
            val raster = java.awt.image.Raster.createInterleavedRaster(java.awt.image.DataBuffer.TYPE_BYTE, width, height, width * 3, 3, intArrayOf(0, 1, 2), null)
            return BufferedImage(model, raster, false, null)
        }
    }

    /**
     * A picture at a moment that must not wait for it, such as the end of a press: the stream comes at full size and rate
     * until this is closed, [take] keeps its latest frame, and [save] writes it later.
     */
    inner class Moment : AutoCloseable {
        private val demand = dev.dockside.device.StreamDemand.fullRate()
        private val size = DeviceManager.getInstance(ctx).requestLongSide(FULL_SIZE)
        private var taken: Frame? = null

        fun take(session: dev.dockside.device.DeviceSession) {
            taken = copyOfLatest(session.frames)
        }

        suspend fun save(): File = withContext(Dispatchers.IO) { write(taken ?: error("No device frame to capture.")) }

        override fun close() {
            size.close()
            demand.close()
        }
    }

    /** Saves the screen as PNG: captured at the device's resolution when it can be, else the latest streamed frame. */
    suspend fun screenshot(): File = withContext(Dispatchers.IO) {
        val session = DeviceManager.getInstance(ctx).session.value
        val frame = session?.captureFull() ?: session?.frames?.value ?: error("No device frame to capture.")
        write(frame)
    }

    private fun write(frame: Frame): File = outputFile("Pictures", "png").also { ImageIO.write(upright(frame), "png", it) }

    fun currentImage(): BufferedImage? = DeviceManager.getInstance(ctx).session.value?.frames?.value?.let(::upright)

    /** Writes the last ~30 seconds to an MP4. */
    suspend fun saveReplay(): File = withContext(Dispatchers.IO) {
        val frames = synchronized(replay) { replay.toList() }
        if (frames.size < 2) error("There is nothing to replay yet.")
        val file = outputFile("Movies", "mp4", prefix = "Replay")
        val process = startEncoder(file)
        DataOutputStream(process.outputStream.buffered(1 shl 16)).use { out -> frames.forEach { writeFrame(out, it) } }
        finishEncoder(process, file)
    }

    /** Records until [stopRecording]. With [shorten], parts in which nothing moves are cut to a second. */
    fun startRecording(shorten: Boolean = ctx.settings.state.shortenStillParts) {
        synchronized(this) {
            if (recorder != null) return
            val file = outputFile("Movies", "mp4", prefix = "Recording")
            val process = startEncoder(file)
            recorder = process
            recordingFile = file
            recorderOut = DataOutputStream(process.outputStream.buffered(1 shl 16))
            recordingDemand = dev.dockside.device.StreamDemand.fullRate()
            // The device's own size: the stream is otherwise only as large as the panel.
            recordingSize = DeviceManager.getInstance(ctx).requestLongSide(FULL_SIZE)
            val out = recorderOut!!
            recordingJob = scope.launch(Dispatchers.IO) { record(shorten) { writeFrame(out, it) } }
            _recording.value = true
        }
    }

    /**
     * Looks at the screen [RECORDING_INTERVAL_MICROS] apart, until cancelled. It does not wait for frames: the last one of
     * a quick change would come too soon after the one before it, and the video would not show the screen the app settles on.
     */
    internal suspend fun record(shorten: Boolean, write: (Encoded) -> Unit) {
        val time = VideoTime(shorten)
        val devices = DeviceManager.getInstance(ctx)
        var seen: Frame? = null
        var showed = false
        var began = 0L
        fun look(micros: Long) {
            val frame = devices.session.value?.frames?.value
            val shows = ctx.settings.state.showTouchesInRecordings && fingers.opacity() > 0
            if (frame == null || frame === seen && !shows && !showed) return
            seen = frame
            showed = shows
            val image = recordingEncoder.draw(frame, Int.MAX_VALUE, shownFingers())
            val at = time.of((image.raster.dataBuffer as java.awt.image.DataBufferInt).data, image.width, micros)
            if (at != null) write(Encoded(at, recordingEncoder.compress()))
        }
        try {
            while (true) {
                began = System.nanoTime()
                look(began / 1000)
                // Always a little, or a slow Mac would never see that it was cancelled.
                delay(maxOf(1, RECORDING_INTERVAL_MICROS / 1000 - (System.nanoTime() - began) / 1_000_000))
            }
        } catch (e: java.io.IOException) {
            docksideLog().info("Recording write failed", e)
        } catch (e: CancellationException) {
            runCatching {
                // What the screen shows now, not too soon after the picture before it either.
                val last = maxOf(System.nanoTime() / 1000, began / 1000 + RECORDING_INTERVAL_MICROS)
                look(last)
                // It stays until the recording was stopped. It may hold a change too small to count as one.
                if (seen != null) write(Encoded(time.end(last + RECORDING_INTERVAL_MICROS), recordingEncoder.compress()))
            }
            throw e
        }
    }

    /** One at a time: a second one must not close the video while the first waits for its last picture. */
    private val stopping = kotlinx.coroutines.sync.Mutex()

    suspend fun stopRecording(): File = withContext(Dispatchers.IO) {
        val (process, out, file) = stopping.withLock { takeRecording() }
        if (process == null || out == null || file == null) error("Not recording.")
        runCatching { out.close() }
        finishEncoder(process, file)
    }

    private suspend fun takeRecording(): Triple<Process?, DataOutputStream?, File?> {
        synchronized(this) { recordingJob }?.cancelAndJoin()
        return synchronized(this) {
            val result = Triple(recorder, recorderOut, recordingFile)
            recordingJob = null
            recorder = null
            recorderOut = null
            recordingFile = null
            recordingDemand?.close()
            recordingDemand = null
            recordingSize?.close()
            recordingSize = null
            _recording.value = false
            result
        }
    }

    private fun startEncoder(file: File): Process {
        val helper = SimHelper.locate() ?: error("Video encoding needs the bundled helper (macOS).")
        return ProcessBuilder(helper.path, "--encode", file.path).redirectErrorStream(true).start()
    }

    private fun finishEncoder(process: Process, file: File): File {
        if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Encoding the video timed out.")
        }
        val output = process.inputStream.bufferedReader().readText()
        if (process.exitValue() != 0 || !file.isFile) error("Encoding the video failed: ${output.take(500)}")
        return file
    }

    private fun writeFrame(out: DataOutputStream, frame: Encoded) {
        out.writeInt(8 + frame.jpeg.size)
        out.writeLong(frame.timestampMicros)
        out.write(frame.jpeg)
        out.flush()
    }

    /** Applies the frame's rotation so videos and screenshots are upright. */
    private fun upright(frame: Frame): BufferedImage {
        val turns = Math.floorMod(frame.rotation, 4)
        val src = frame.image
        if (turns == 0) return src
        val w = if (turns % 2 == 0) src.width else src.height
        val h = if (turns % 2 == 0) src.height else src.width
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.translate(w / 2.0, h / 2.0)
        g.rotate(Math.toRadians(90.0 * turns))
        g.drawImage(src, -src.width / 2, -src.height / 2, null)
        g.dispose()
        return out
    }

    private fun outputFile(folder: String, extension: String, prefix: String = "Screenshot"): File {
        val dir = File(System.getProperty("user.home"), "$folder/Dockside").apply { mkdirs() }
        val device = DeviceManager.getInstance(ctx).selected.value?.name?.replace(Regex("[^A-Za-z0-9 ]"), "") ?: "Device"
        val stamp = SimpleDateFormat("yyyy-MM-dd 'at' HH.mm.ss").format(Date())
        return File(dir, "$prefix $device $stamp.$extension")
    }

    override fun close() {
        synchronized(this) {
            recordingJob?.cancel()
            runCatching { recorderOut?.close() }
            recorder?.destroy()
            recordingDemand?.close()
            recordingSize?.close()
        }
        replayFrameSize.close()
        clearReplay()
    }

    companion object : ServiceKey<RecordingService>(::RecordingService) {
        /** The latest of [frames], copied: the stream draws over a frame once two newer ones are out. Null when it kept doing so for [COPY_NANOS]: the finger is down meanwhile. */
        internal fun copyOfLatest(frames: kotlinx.coroutines.flow.StateFlow<Frame?>, clock: () -> Long = System::nanoTime): Frame? {
            val began = clock()
            do {
                val frame = frames.value ?: return null
                // The pixels as they are: drawing is slow the first time.
                val copy = BufferedImage(frame.image.colorModel, frame.image.copyData(null), frame.image.isAlphaPremultiplied, null)
                if (frames.value.let { it != null && it.seq - frame.seq in 0..1 }) return Frame(copy, frame.seq, frame.timestampNanos, frame.rotation)
            } while (clock() - began < COPY_NANOS)
            return null
        }

        /** With the press before it, still shorter than a long press. A copy takes a few milliseconds. */
        internal const val COPY_NANOS = 100_000_000L

        const val REPLAY_INTERVAL_MICROS = 1_000_000L / 10
        const val RECORDING_INTERVAL_MICROS = 1_000_000L / 15
        const val REPLAY_MICROS = 30_000_000L
        const val MAX_REPLAY_BYTES = 32L * 1024 * 1024
        const val REPLAY_LONG_SIDE = 1280
        /** Larger than any screen: the device's own size (each stream caps it there). */
        const val FULL_SIZE = 100_000
        const val REPLAY_QUALITY = 0.7f
        const val RECORDING_QUALITY = 0.8f
    }
}
