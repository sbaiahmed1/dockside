package dev.dockside.device.ios

import com.intellij.openapi.diagnostic.thisLogger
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
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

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
            while (isActive) {
                try {
                    val bytes = Simctl.screenshotJpeg(device.id)
                    val image = ImageIO.read(ByteArrayInputStream(bytes))
                    if (image != null) publish(image)
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    thisLogger().info("simctl screenshot failed", e)
                    if (failures >= 5) {
                        fail("Could not capture the simulator screen: ${e.message}")
                        return@launch
                    }
                }
                delay(150)
            }
        }
    }

    override suspend fun touch(event: TouchEvent) {}
    override suspend fun key(input: KeyInput) {}
    override suspend fun button(button: HardwareButton) {}
    override suspend fun rotate(orientation: Orientation) {}
}
