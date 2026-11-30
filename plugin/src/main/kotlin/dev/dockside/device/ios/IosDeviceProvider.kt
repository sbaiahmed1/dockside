package dev.dockside.device.ios

import com.intellij.openapi.util.SystemInfo
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.device.DeviceProvider
import dev.dockside.device.DeviceSession
import kotlinx.coroutines.CoroutineScope

class IosDeviceProvider : DeviceProvider {
    override val platform = DevicePlatform.IOS

    override suspend fun unavailableReason(): String? {
        if (!SystemInfo.isMac) return "iOS Simulator requires macOS."
        if (!Simctl.isAvailable()) return "Xcode command-line tools not found (xcrun simctl)."
        return null
    }

    override suspend fun list(): List<DeviceDescriptor> = Simctl.listDevices() + runCatching { Devicectl.list() }.getOrDefault(emptyList())

    override suspend fun boot(device: DeviceDescriptor): DeviceDescriptor {
        if (Devicectl.isPhysical(device)) return device
        Simctl.boot(device.id)
        return device.copy(running = true)
    }

    override suspend fun shutdown(device: DeviceDescriptor) {
        if (!Devicectl.isPhysical(device)) Simctl.shutdown(device.id)
    }

    override fun openSession(device: DeviceDescriptor, scope: CoroutineScope): DeviceSession {
        val helper = SimHelper.locate()
        if (Devicectl.isPhysical(device)) {
            // Shown view-only through the helper's screen capture (cable needed); taps stay on the device.
            return if (helper != null) SimHelperSession(device, scope, helper, viewOnly = true)
            else dev.dockside.device.android.UnavailableSession(device, scope,
                "${device.name} is a physical device: its screen is not shown here. Run App builds the app for it (signing with your team), installs and launches it; logs, the debugger and the inspectors work as usual.")
        }
        return if (helper != null) SimHelperSession(device, scope, helper) else SimctlScreenshotSession(device, scope)
    }
}
