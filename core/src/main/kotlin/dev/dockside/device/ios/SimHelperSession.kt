package dev.dockside.device.ios

import dev.dockside.util.stopOnCancel
import dev.dockside.core.host.docksideLog
import dev.dockside.device.BaseDeviceSession
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.HardwareButton
import dev.dockside.device.HidKeys
import dev.dockside.device.EditKey
import dev.dockside.device.KeyInput
import dev.dockside.device.SpecialKey
import dev.dockside.device.Orientation
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.displayedToNative
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream

/**
 * Streams an iOS simulator through `dockside-sim-helper`: JPEG frames on its stdout, JSON-line input
 * commands on its stdin (see sim-helper/Sources/HelperCore/Protocol.swift). With [viewOnly], the
 * screen of a physical device connected with a cable ([physical]): frames only, no input.
 */
class SimHelperSession(
    device: DeviceDescriptor,
    parent: CoroutineScope,
    private val helper: File,
    private val viewOnly: Boolean = false,
) : BaseDeviceSession(device, parent) {
    override val capabilities = if (viewOnly) {
        SessionCapabilities(interactive = false, multiTouch = false, rotation = false, buttons = emptySet(), backend = "screen capture (view only)")
    } else {
        SessionCapabilities(
            interactive = true,
            multiTouch = true,
            rotation = true,
            buttons = setOf(HardwareButton.HOME, HardwareButton.LOCK, HardwareButton.VOLUME_UP, HardwareButton.VOLUME_DOWN),
            backend = "simulator helper",
        )
    }

    private fun arguments(): List<String> = if (viewOnly) {
        listOf(helper.path, "--capture-device", Devicectl.udid(device), "--name", device.name)
    } else {
        listOf(helper.path, "--udid", device.id)
    }

    private var process: Process? = null
    private var stdin: OutputStream? = null
    private val writeLock = Any()

    /** Clockwise quarter turns to show the framebuffer upright: it never turns, and a foldable's inner one lies on its side. */
    private val displayTurns: Int get() = turnsOf(panel)
    private fun turnsOf(panel: Panel?) = (orientationTurns + if (panel?.inner == true) 1 else 0) % 4
    @Volatile private var orientationTurns = 0

    /** The screen of a foldable that is lit. */
    private data class Panel(val screen: Int, val inner: Boolean)
    @Volatile private var panel: Panel? = null
    private val _unfolded = MutableStateFlow<Boolean?>(null)
    override val unfolded = _unfolded.asStateFlow()
    @Volatile override var foldable = false
        private set
    /** The fold that is waited for, and its number, which the helper's answer has too. */
    private class Folding(val id: Int, val answer: CompletableDeferred<String?>)
    @Volatile private var folding: Folding? = null
    private val folds = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var viewport: Pair<Int, Int>? = null
    /** Whether the helper can send input; null until it said so, which may be after the first frame. */
    private val input = MutableStateFlow<Boolean?>(null)
    val inputReady: Boolean get() = input.value == true

    override suspend fun start() = withContext(Dispatchers.IO) {
        val started = try {
            ProcessBuilder(arguments()).start()
        } catch (e: Exception) {
            fail("Could not start the simulator helper: ${e.message}")
            return@withContext
        }
        process = started
        stdin = started.outputStream
        scope.launch(Dispatchers.IO) { readStderr(started) }
        // Cancelled (the session closing, the IDE unloading the plugin): stop the helper, which ends the read.
        scope.launch(Dispatchers.IO) { stopOnCancel({ stopHelper(started) }) { readFrames(started) } }
    }

    private fun readStderr(process: Process) {
        process.errorStream.bufferedReader().useLines { lines ->
            lines.forEach { docksideLog().info(it) }
        }
    }

    /** The frame's JPEG (after the 8-byte size header), copied out of the reused buffer, when the host keeps them. */
    private fun encoded(payload: ByteArray, length: Int): ByteArray? =
        if (dev.dockside.device.JpegFrames.keepEncoded) payload.copyOfRange(8, length) else null

    private fun readFrames(process: Process) {
        val input = DataInputStream(process.inputStream.buffered(1 shl 16))
        // Frames are decoded into reused images from a reused buffer: nothing is allocated per frame.
        val frames = dev.dockside.device.JpegFrames()
        val gate = dev.dockside.device.StreamDemand.Gate()
        val keep = dev.dockside.device.JpegFrames.Kept()
        try {
            while (true) {
                val type = input.readUnsignedByte()
                val length = input.readInt()
                val payload = frames.buffer(length)
                input.readFully(payload, 0, length)
                when (type) {
                    FRAME -> {
                        val of = panel
                        gate.offer(
                            now = { frames.decode(payload, 8, length - 8)?.let { publish(it, turnsOf(of), encoded(payload, length)) } },
                            later = {
                                val copy = keep.copy(payload, length)
                                // Not once the other screen is lit.
                                ({ if (of == panel) frames.decode(copy, 8, length - 8)?.let { publish(it, turnsOf(of), encoded(copy, length)) } })
                            },
                        )
                    }
                    EVENT -> handleEvent(Json.parseToJsonElement(String(payload, 0, length, Charsets.UTF_8)).jsonObject)
                }
            }
        } catch (_: EOFException) {
        } catch (e: Exception) {
            docksideLog().info("Simulator helper stream ended", e)
        } finally {
            frames.dispose()
            helperGone()
        }
        val exit = runCatching { process.waitFor() }.getOrNull()
        if (status.value !is dev.dockside.device.SessionStatus.Closed && status.value !is dev.dockside.device.SessionStatus.Failed) {
            fail(if (viewOnly) "The screen of ${device.name} stopped (code $exit)." else "The simulator helper exited (code $exit).")
        }
    }

    private fun handleEvent(event: JsonObject) {
        when (event["event"]?.jsonPrimitive?.content) {
            "input" -> {
                val ready = event["ready"]?.jsonPrimitive?.boolean == true
                input.value = ready
                if (!ready) docksideLog().warn("Simulator input unavailable: ${event["message"]}")
            }
            "foldable" -> foldable = true
            "panel" -> {
                val inner = event["inner"]?.jsonPrimitive?.boolean == true
                panel = Panel(event["screen"]?.jsonPrimitive?.int ?: 0, inner)
                _unfolded.value = inner
                viewport?.let { (w, h) -> setViewportSize(w, h) }
            }
            // A late answer to a fold given up on is not the one waited for.
            "hinge" -> folding?.takeIf { it.id == event["id"]?.jsonPrimitive?.int }?.answer?.complete(event["problem"]?.jsonPrimitive?.content)
            "fatal" -> {
                helperGone()
                fail(event["message"]?.jsonPrimitive?.content ?: "The simulator helper failed.")
            }
            "error" -> docksideLog().warn("Simulator helper: ${event["message"]}")
        }
    }

    /** Nothing more is heard of the helper: what waits for it holds up the input of the next device. */
    private fun helperGone() {
        input.compareAndSet(null, false)
        folding?.answer?.completeExceptionally(IllegalStateException("The connection to ${device.name} broke."))
    }

    /** False when it could not be written. */
    private fun send(command: JsonObject): Boolean {
        val out = stdin ?: return false
        val line = (command.toString() + "\n").toByteArray()
        synchronized(writeLock) {
            return try {
                out.write(line)
                out.flush()
                true
            } catch (e: Exception) {
                docksideLog().info("Could not write to the simulator helper", e)
                false
            }
        }
    }

    override suspend fun captureFull(): dev.dockside.device.Frame? {
        if (viewOnly) return null
        // Of a foldable, simctl wants to know which screen, and turns the picture itself.
        val screen = panel?.screen
        return simulatorScreenshot(device.id, screen)?.let { captured(it, likeStream = screen == null) }
    }

    override fun setViewportSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        viewport = width to height
        // Limits apply to the framebuffer, which does not turn.
        val (w, h) = if (displayTurns % 2 == 0) width to height else height to width
        send(buildJsonObject { put("cmd", "maxSize"); put("width", w); put("height", h) })
    }

    override suspend fun touch(event: TouchEvent) {
        if (viewOnly) return
        val points = buildJsonArray {
            event.points.take(2).forEach { p ->
                val native = displayedToNative(p, displayTurns)
                add(JsonArray(listOf(JsonPrimitive(native.x), JsonPrimitive(native.y))))
            }
        }
        val phase = when (event.phase) {
            TouchPhase.DOWN -> "down"
            TouchPhase.MOVE -> "move"
            TouchPhase.UP -> "up"
        }
        val sent = send(buildJsonObject { put("cmd", "touch"); put("phase", phase); put("points", points) })
        // A finger that went down before the helper stopped still goes up.
        if (sent || event.phase == TouchPhase.UP) touched(event)
    }

    /** One key, text or cleared field at a time. */
    private val typing = kotlinx.coroutines.sync.Mutex()

    override suspend fun key(input: KeyInput) { typing.withLock { press(input) } }

    private fun press(input: KeyInput): Boolean {
        if (viewOnly) return false
        return when (input) {
            is KeyInput.Special -> send(buildJsonObject { put("cmd", "keypress"); put("usage", input.key.hidUsage) })
            // The helper types with the keys of the Mac's keyboard layout, which the simulator applies
            // (US key codes would give "Qdq" for "Ada" on a French layout).
            is KeyInput.Text -> send(buildJsonObject { put("cmd", "type"); put("text", input.text) })
        }
    }

    /** The helper drops keys without a word when it cannot reach the simulator's keyboard. */
    private suspend fun takesInput() = !viewOnly && withTimeoutOrNull(INPUT_WAIT_MS) { input.first { it != null } } == true

    private fun shortcut(key: EditKey) = send(buildJsonObject { put("cmd", "shortcut"); put("key", key.letter.toString()) })

    override suspend fun edit(key: EditKey) = typing.withLock {
        if (!takesInput()) throw UnsupportedOperationException("${device.name} does not take input from Dockside now.")
        if (!shortcut(key)) throw IllegalStateException("The connection to ${device.name} broke.")
    }

    override suspend fun clearField(text: String): Int? = typing.withLock {
        if (!takesInput()) throw UnsupportedOperationException("${device.name} does not take input from Dockside now: nothing was cleared.")
        val cleared = shortcut(EditKey.SELECT_ALL) && press(KeyInput.Special(SpecialKey.BACKSPACE))
        if (cleared && text.isNotEmpty()) kotlinx.coroutines.delay(CLEAR_GAP_MS)
        if (!cleared || text.isNotEmpty() && !press(KeyInput.Text(text))) throw IllegalStateException("The connection to ${device.name} broke while the field was cleared. Look at it before you go on.")
        null
    }

    override suspend fun button(button: HardwareButton) {
        if (viewOnly) return
        val name = when (button) {
            HardwareButton.HOME -> "home"
            HardwareButton.LOCK -> "lock"
            HardwareButton.VOLUME_UP -> "volumeUp"
            HardwareButton.VOLUME_DOWN -> "volumeDown"
            HardwareButton.BACK, HardwareButton.APP_SWITCH -> return
        }
        send(buildJsonObject { put("cmd", "button"); put("name", name) })
    }

    override suspend fun rotate(orientation: Orientation) {
        if (viewOnly) return
        val (value, turns) = when (orientation) {
            Orientation.PORTRAIT -> "portrait" to 0
            Orientation.LANDSCAPE_LEFT -> "landscape-left" to 3
            Orientation.PORTRAIT_UPSIDE_DOWN -> "pud" to 2
            Orientation.LANDSCAPE_RIGHT -> "landscape-right" to 1
        }
        orientationTurns = turns
        send(buildJsonObject { put("cmd", "orientation"); put("value", value) })
        // Re-publish the last frame so the view rotates immediately.
        frames.value?.let { publish(it.image, displayTurns) }
    }

    override suspend fun fold(angle: Int) {
        if (!foldable) super.fold(angle)
        if (!takesInput()) throw IllegalStateException("${device.name} does not take input from Dockside now.")
        val fold = Folding(folds.incrementAndGet(), CompletableDeferred())
        folding = fold
        try {
            if (!send(buildJsonObject { put("cmd", "hinge"); put("angle", angle); put("id", fold.id) })) throw IllegalStateException("The connection to ${device.name} broke.")
            withTimeout(FOLD_TIMEOUT_MS) { fold.answer.await() }?.let { throw IllegalStateException(it) }
        } catch (_: TimeoutCancellationException) {
            throw IllegalStateException("${device.name} did not finish folding.")
        } finally {
            folding = null
        }
    }

    override fun onClose() {
        helperGone()
        process?.let(::stopHelper)
    }

    /** Closing stdin makes the helper exit; force it after a grace period without blocking the caller. */
    private fun stopHelper(p: Process) {
        runCatching { p.outputStream.close() }
        java.util.concurrent.CompletableFuture.delayedExecutor(2, java.util.concurrent.TimeUnit.SECONDS).execute {
            if (p.isAlive) p.destroyForcibly()
        }
    }

    private companion object {
        /** For the field to take the deletion in before the text. */
        private const val CLEAR_GAP_MS = 30L

        /** For the helper to say whether it can send input, while the session starts. */
        private const val INPUT_WAIT_MS = 5_000L

        /** More than the helper takes to try twice. */
        private const val FOLD_TIMEOUT_MS = 15_000L
        const val FRAME = 1
        const val EVENT = 2
    }
}
