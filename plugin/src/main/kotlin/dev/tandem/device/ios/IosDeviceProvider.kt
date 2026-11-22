package dev.tandem.device.ios

import com.intellij.openapi.util.SystemInfo
import dev.tandem.device.DeviceDescriptor
import dev.tandem.device.DevicePlatform
import dev.tandem.device.DeviceProvider
import dev.tandem.device.DeviceSession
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
        if (Devicectl.isPhysical(device)) {
            return dev.tandem.device.android.UnavailableSession(device, scope,
                "${device.name} is a physical device: its screen is not mirrored here. Run App builds the app for it (signing with your team), installs and launches it; logs, the debugger and the inspectors work as usual.")
        }
        val helper = SimHelper.locate()
        return if (helper != null) SimHelperSession(device, scope, helper) else SimctlScreenshotSession(device, scope)
    }
}
