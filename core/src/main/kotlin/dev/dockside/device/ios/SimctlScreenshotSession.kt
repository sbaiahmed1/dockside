package dev.dockside.device.ios

import dev.dockside.core.host.docksideLog
import dev.dockside.device.BaseDeviceSession
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.TouchEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * View-only fallback: polls `simctl io screenshot`. Used when the simulator helper is unavailable.
 */
class SimctlScreenshotSession(device: DeviceDescriptor, parent: CoroutineScope) : BaseDeviceSession(device, parent) {
    override val capabilities = SessionCapabilities(
        interactive = false,
        multiTouch = false,
        rotation = false,
        buttons = emptySet(),
        backend = "simctl screenshots (view only)",
    )

    override suspend fun start() {
        scope.launch {
            var failures = 0
            val jpeg = dev.dockside.device.JpegFrames()
            while (isActive) {
                try {
                    val bytes = Simctl.screenshotJpeg(device.id)
                    val image = jpeg.decode(bytes, 0, bytes.size)
                    if (image != null) publish(image)
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    docksideLog().info("simctl screenshot failed", e)
                    if (failures >= 5) {
                        fail("Could not capture the simulator screen: ${e.message}")
                        return@launch
                    }
                }
                delay(150)
            }
        }
    }

    override suspend fun captureFull(): dev.dockside.device.Frame? = simulatorScreenshot(device.id)?.let { captured(it, likeStream = true) }

    override suspend fun touch(event: TouchEvent) {}
    override suspend fun key(input: KeyInput) {}
    override suspend fun button(button: HardwareButton) {}
    override suspend fun rotate(orientation: Orientation) {}
}

/** The simulator's screen at full resolution (`simctl io screenshot`), or null. */
internal suspend fun simulatorScreenshot(udid: String, screen: Int? = null): java.awt.image.BufferedImage? = runCatching {
    javax.imageio.ImageIO.read(Simctl.screenshotJpeg(udid, screen).inputStream())
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
