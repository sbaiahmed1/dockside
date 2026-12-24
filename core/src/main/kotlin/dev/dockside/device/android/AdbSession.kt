package dev.dockside.device.android

import dev.dockside.core.host.docksideLog
import dev.dockside.device.BaseDeviceSession
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.HardwareButton
import dev.dockside.device.EditKey
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * A device reached over adb only (a phone on USB or Wi-Fi). The screen comes from [PhoneScreens]
 * (one capture per phone, shared by every project showing it); input goes through one `adb shell`
 * kept open. Emulators use the faster gRPC session.
 */
class AdbSession(device: DeviceDescriptor, scope: CoroutineScope, private val adb: Adb) : BaseDeviceSession(device, scope) {
    override val capabilities = SessionCapabilities(
        interactive = true, multiTouch = false, rotation = false,
        buttons = setOf(HardwareButton.HOME, HardwareButton.BACK, HardwareButton.APP_SWITCH, HardwareButton.LOCK, HardwareButton.VOLUME_UP, HardwareButton.VOLUME_DOWN),
        backend = "adb (video)",
    )

    private val shell = AdbShell(adb)
    private var screen: PhoneScreen? = null
    /** Where [screen] came from: released there, not looked up again while the IDE is unloading the plugin. */
    private var screens: PhoneScreens? = null

    /** The display in pixels, as input coordinates use it (portrait; swapped when the frames are landscape). */
    private var size: Pair<Int, Int>? = null
    /** `input motionevent` (Android 11+): a drag follows the pointer instead of being sent on release. */
    private var motionEvents = false

    private var down: Pair<Int, Int>? = null
    private var downAt = 0L
    private var dragging = false
    private val pendingMove = AtomicReference<Pair<Int, Int>?>(null)
    private var moveJob: Job? = null

    override suspend fun captureFull(): dev.dockside.device.Frame? =
        adb.screencap()?.let { runCatching { javax.imageio.ImageIO.read(it.inputStream()) }.getOrNull() }?.let { captured(it) }

    override suspend fun start() {
        size = adb.displaySize()
        motionEvents = (adb.sdkLevel() ?: 0) >= 30
        val owner = PhoneScreens.getInstance()
        val shared = owner.acquire(adb)
        screens = owner
        screen = shared
        scope.launch { shared.images.collect { image -> if (image != null) publish(image) } }
        scope.launch { shared.problem.collect { problem -> if (problem != null) fail("${device.name}: $problem") } }
    }

    private fun pixels(x: Double, y: Double): Pair<Int, Int> {
        var (w, h) = size ?: (1080 to 2400)
        val image = frames.value?.image
        if (image != null && (image.width > image.height) != (w > h)) w = h.also { h = w }
        return (x * w).toInt().coerceIn(0, w - 1) to (y * h).toInt().coerceIn(0, h - 1)
    }

    /**
     * A press that stays put becomes one `input tap` (or a long press, held as long); once it moves, the
     * drag is sent as it happens with `input motionevent`, the moves coalesced to what the phone keeps up with.
     */
    override suspend fun touch(event: TouchEvent) {
        val p = event.points.firstOrNull() ?: return
        touched(event)
        val (x, y) = pixels(p.x, p.y)
        when (event.phase) {
            TouchPhase.DOWN -> {
                down = x to y
                downAt = System.currentTimeMillis()
                dragging = false
            }
            TouchPhase.MOVE -> {
                val (sx, sy) = down ?: return
                if (!motionEvents) return
                if (!dragging) {
                    if (kotlin.math.hypot((x - sx).toDouble(), (y - sy).toDouble()) < MOVE_SLOP) return
                    dragging = true
                    send("input motionevent DOWN $sx $sy")
                }
                pendingMove.set(x to y)
                if (moveJob?.isActive != true) moveJob = scope.launch {
                    while (true) {
                        val (mx, my) = pendingMove.getAndSet(null) ?: break
                        send("input motionevent MOVE $mx $my")
                    }
                }
            }
            TouchPhase.UP -> {
                val (sx, sy) = down ?: return
                down = null
                if (dragging) {
                    moveJob?.join()
                    pendingMove.set(null)
                    send("input motionevent UP $x $y")
                    return
                }
                val held = (System.currentTimeMillis() - downAt).coerceIn(if (event.held) 1 else 50, 3000)
                send(press(sx, sy, x, y, held, exact = event.held))
            }
        }
    }

    private suspend fun send(command: String) {
        try {
            shell.run(command)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            docksideLog().info("${device.name}: $command failed", e)
            // Whoever sent it must not take it for done.
            throw e
        }
    }

    override suspend fun key(input: KeyInput) {
        when (input) {
            // `input text` needs spaces as %s.
            is KeyInput.Text -> send(typed(input.text))
            is KeyInput.Special -> KEYCODES[input.key]?.let { send("input keyevent $it") }
        }
    }

    private fun typed(text: String) = "input text " + AdbShell.quote(text.replace(" ", "%s"))

    override suspend fun edit(key: EditKey) = send(editCommand(adb, key))

    /** In one command, which no other key gets into. */
    override suspend fun clearField(text: String): Int? {
        send(if (text.isEmpty()) CLEAR_FIELD else "$CLEAR_FIELD && ${typed(text)}")
        return clearedAtMost(adb)
    }

    override suspend fun button(button: HardwareButton) {
        val code = when (button) {
            HardwareButton.HOME -> "KEYCODE_HOME"
            HardwareButton.BACK -> "KEYCODE_BACK"
            HardwareButton.APP_SWITCH -> "KEYCODE_APP_SWITCH"
            HardwareButton.LOCK -> "KEYCODE_POWER"
            HardwareButton.VOLUME_UP -> "KEYCODE_VOLUME_UP"
            HardwareButton.VOLUME_DOWN -> "KEYCODE_VOLUME_DOWN"
        }
        send("input keyevent $code")
    }

    override suspend fun rotate(orientation: Orientation) {}

    override fun onClose() {
        screen?.let { screens?.release(it) }
        screen = null
        screens = null
        shell.close()
    }

    companion object {
        /** Pixels a press may move and still be a tap. */
        private const val MOVE_SLOP = 20

        /**
         * A press from one point to another, in pixels. `input tap` lifts the finger at once, so a long press, one that is to
         * last [exact]ly [ms], and a swipe on Android 10 and older are a swipe.
         */
        internal fun press(fromX: Int, fromY: Int, toX: Int, toY: Int, ms: Long, exact: Boolean): String =
            if (!exact && ms < 500 && kotlin.math.hypot((toX - fromX).toDouble(), (toY - fromY).toDouble()) < MOVE_SLOP) "input tap $fromX $fromY"
            else "input swipe $fromX $fromY $toX $toY $ms"

        private val KEYCODES = mapOf(
            SpecialKey.ENTER to "KEYCODE_ENTER", SpecialKey.BACKSPACE to "KEYCODE_DEL", SpecialKey.DELETE to "KEYCODE_FORWARD_DEL",
            SpecialKey.TAB to "KEYCODE_TAB", SpecialKey.ESCAPE to "KEYCODE_ESCAPE", SpecialKey.ARROW_LEFT to "KEYCODE_DPAD_LEFT",
            SpecialKey.ARROW_RIGHT to "KEYCODE_DPAD_RIGHT", SpecialKey.ARROW_UP to "KEYCODE_DPAD_UP", SpecialKey.ARROW_DOWN to "KEYCODE_DPAD_DOWN",
        )
    }
}
