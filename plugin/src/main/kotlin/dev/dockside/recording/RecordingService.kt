package dev.dockside.recording

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.dockside.device.DeviceManager
import dev.dockside.device.Frame
import dev.dockside.device.ios.SimHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
 */
@Service(Service.Level.PROJECT)
class RecordingService(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private class Encoded(val timestampMicros: Long, val jpeg: ByteArray)

    private val replay = ArrayDeque<Encoded>()
    private var replayBytes = 0L

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()
    private var recorder: Process? = null
    private var recorderOut: DataOutputStream? = null
    private var recordingFile: File? = null
    /** A recording gets every frame, even with the device window hidden. */
    private var recordingDemand: Disposable? = null
    private var lastFrameMicros = 0L

    init {
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch(Dispatchers.Default) {
            DeviceManager.getInstance(project).session
                .flatMapLatest { it?.frames ?: flowOf(null) }
                .filterNotNull()
                .conflate()
                .collect(::onFrame)
        }
    }

    private fun onFrame(frame: Frame) {
        val micros = frame.timestampNanos / 1000
        if (micros - lastFrameMicros < FRAME_INTERVAL_MICROS) return
        lastFrameMicros = micros
        val jpeg = runCatching { encodeJpeg(upright(frame)) }.getOrNull() ?: return
        val encoded = Encoded(micros, jpeg)
        synchronized(replay) {
            replay.addLast(encoded)
            replayBytes += jpeg.size
            while (replay.isNotEmpty() && (micros - replay.first().timestampMicros > REPLAY_MICROS || replayBytes > MAX_REPLAY_BYTES)) {
                replayBytes -= replay.removeFirst().jpeg.size
            }
        }
        synchronized(this) {
            recorderOut?.let { out -> runCatching { writeFrame(out, encoded) }.onFailure { thisLogger().info("Recording write failed", it) } }
        }
    }

    /** Saves the current frame as PNG and returns the file. */
    suspend fun screenshot(): File = withContext(Dispatchers.IO) {
        val frame = DeviceManager.getInstance(project).session.value?.frames?.value ?: error("No device frame to capture.")
        val file = outputFile("Pictures", "png")
        ImageIO.write(upright(frame), "png", file)
        file
    }

    fun currentImage(): BufferedImage? = DeviceManager.getInstance(project).session.value?.frames?.value?.let(::upright)

    /** Writes the last ~30 seconds to an MP4. */
    suspend fun saveReplay(): File = withContext(Dispatchers.IO) {
        val frames = synchronized(replay) { replay.toList() }
        if (frames.size < 2) error("There is nothing to replay yet.")
        val file = outputFile("Movies", "mp4", prefix = "Replay")
        val process = startEncoder(file)
        DataOutputStream(process.outputStream.buffered(1 shl 16)).use { out -> frames.forEach { writeFrame(out, it) } }
        finishEncoder(process, file)
    }

    fun startRecording() {
        synchronized(this) {
            if (recorder != null) return
            val file = outputFile("Movies", "mp4", prefix = "Recording")
            val process = startEncoder(file)
            recorder = process
            recordingFile = file
            recorderOut = DataOutputStream(process.outputStream.buffered(1 shl 16))
            recordingDemand = dev.dockside.device.StreamDemand.fullRate()
        }
        _recording.value = true
    }

    suspend fun stopRecording(): File = withContext(Dispatchers.IO) {
        val (process, out, file) = synchronized(this@RecordingService) {
            val result = Triple(recorder, recorderOut, recordingFile)
            recorder = null
            recorderOut = null
            recordingFile = null
            recordingDemand?.dispose()
            recordingDemand = null
            result
        }
        _recording.value = false
        if (process == null || out == null || file == null) error("Not recording.")
        runCatching { out.close() }
        finishEncoder(process, file)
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

    private fun encodeJpeg(image: BufferedImage): ByteArray {
        val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) image else BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also {
            it.createGraphics().apply { drawImage(image, 0, 0, null); dispose() }
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val bytes = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(bytes).use { stream ->
            writer.output = stream
            val params = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.8f
            }
            writer.write(null, IIOImage(rgb, null, null), params)
        }
        writer.dispose()
        return bytes.toByteArray()
    }

    private fun outputFile(folder: String, extension: String, prefix: String = "Screenshot"): File {
        val dir = File(System.getProperty("user.home"), "$folder/Dockside").apply { mkdirs() }
        val device = DeviceManager.getInstance(project).selected.value?.name?.replace(Regex("[^A-Za-z0-9 ]"), "") ?: "Device"
        val stamp = SimpleDateFormat("yyyy-MM-dd 'at' HH.mm.ss").format(Date())
        return File(dir, "$prefix $device $stamp.$extension")
    }

    override fun dispose() {
        synchronized(this) {
            runCatching { recorderOut?.close() }
            recorder?.destroy()
        }
    }

    companion object {
        const val FRAME_INTERVAL_MICROS = 1_000_000L / 15
        const val REPLAY_MICROS = 30_000_000L
        const val MAX_REPLAY_BYTES = 150L * 1024 * 1024

        fun getInstance(project: Project): RecordingService = project.service()
    }
}
