package dev.tandem.device.android

import dev.tandem.device.BaseDeviceSession
import dev.tandem.device.DeviceDescriptor
import dev.tandem.device.HardwareButton
import dev.tandem.device.KeyInput
import dev.tandem.device.Orientation
import dev.tandem.device.SessionCapabilities
import dev.tandem.device.SpecialKey
import dev.tandem.device.TouchEvent
import dev.tandem.device.TouchPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.imageio.ImageIO

/**
 * A device reached over adb only (a phone on USB or Wi-Fi): the screen is captured with screencap
 * (a few frames a second), input goes through `adb shell input`. Emulators use the faster gRPC session.
 */
class AdbSession(device: DeviceDescriptor, scope: CoroutineScope, private val adb: Adb) : BaseDeviceSession(device, scope) {
    override val capabilities = SessionCapabilities(
        interactive = true, multiTouch = false, rotation = false,
        buttons = setOf(HardwareButton.HOME, HardwareButton.BACK, HardwareButton.APP_SWITCH, HardwareButton.LOCK, HardwareButton.VOLUME_UP, HardwareButton.VOLUME_DOWN),
        backend = "adb (screencap)",
    )

    private var size: Pair<Int, Int>? = null
    private var down: Pair<Double, Double>? = null
    private var downAt = 0L

    override suspend fun start() {
        size = adb.displaySize()
        scope.launch {
            var failures = 0
            while (isActive) {
                val png = adb.screencap()
                val image = png?.let { runCatching { ImageIO.read(it.inputStream()) }.getOrNull() }
                if (image != null) {
                    failures = 0
                    size = image.width to image.height
                    publish(image)
                } else if (++failures == 5) {
                    fail("${device.name}: the screen could not be captured (is the phone unlocked and authorised for USB debugging?)")
                }
                delay(150)
            }
        }
    }

    private fun pixels(x: Double, y: Double): Pair<Int, Int> {
        val (w, h) = size ?: (1080 to 2400)
        return (x * w).toInt() to (y * h).toInt()
    }

    override suspend fun touch(event: TouchEvent) {
        val p = event.points.firstOrNull() ?: return
        when (event.phase) {
            TouchPhase.DOWN -> {
                down = p.x to p.y
                downAt = System.currentTimeMillis()
            }
            TouchPhase.MOVE -> {}
            TouchPhase.UP -> {
                val (sx, sy) = down ?: return
                down = null
                val (x1, y1) = pixels(sx, sy)
                val (x2, y2) = pixels(p.x, p.y)
                val held = (System.currentTimeMillis() - downAt).coerceIn(50, 3000)
                if (kotlin.math.hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()) < 20 && held < 500) {
                    adb.shell("input", "tap", "$x1", "$y1")
                } else {
                    adb.shell("input", "swipe", "$x1", "$y1", "$x2", "$y2", "$held")
                }
            }
        }
    }

    override suspend fun key(input: KeyInput) {
        when (input) {
            // `input text` needs spaces as %s and shell characters escaped.
            is KeyInput.Text -> adb.shell("input", "text", "'" + input.text.replace("'", "'\\''").replace(" ", "%s") + "'")
            is KeyInput.Special -> KEYCODES[input.key]?.let { adb.shell("input", "keyevent", it) }
        }
    }

    override suspend fun button(button: HardwareButton) {
        val code = when (button) {
            HardwareButton.HOME -> "KEYCODE_HOME"
            HardwareButton.BACK -> "KEYCODE_BACK"
            HardwareButton.APP_SWITCH -> "KEYCODE_APP_SWITCH"
            HardwareButton.LOCK -> "KEYCODE_POWER"
            HardwareButton.VOLUME_UP -> "KEYCODE_VOLUME_UP"
            HardwareButton.VOLUME_DOWN -> "KEYCODE_VOLUME_DOWN"
            else -> return
        }
        adb.shell("input", "keyevent", code)
    }

    override suspend fun rotate(orientation: Orientation) {}

    companion object {
        private val KEYCODES = mapOf(
            SpecialKey.ENTER to "KEYCODE_ENTER", SpecialKey.BACKSPACE to "KEYCODE_DEL", SpecialKey.DELETE to "KEYCODE_FORWARD_DEL",
            SpecialKey.TAB to "KEYCODE_TAB", SpecialKey.ESCAPE to "KEYCODE_ESCAPE", SpecialKey.ARROW_LEFT to "KEYCODE_DPAD_LEFT",
            SpecialKey.ARROW_RIGHT to "KEYCODE_DPAD_RIGHT", SpecialKey.ARROW_UP to "KEYCODE_DPAD_UP", SpecialKey.ARROW_DOWN to "KEYCODE_DPAD_DOWN",
        )
    }
}
