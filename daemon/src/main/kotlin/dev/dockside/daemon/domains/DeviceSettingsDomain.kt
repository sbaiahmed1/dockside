package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.Choice
import dev.dockside.daemon.protocol.ClipboardText
import dev.dockside.daemon.protocol.EditShortcut
import dev.dockside.daemon.protocol.EditedOnDevice
import dev.dockside.device.EditKey
import dev.dockside.daemon.protocol.DeviceSettingsCapabilities
import dev.dockside.daemon.protocol.DeviceSettingsProtocol
import dev.dockside.daemon.protocol.EditorProtocol
import dev.dockside.daemon.protocol.FilesSent
import dev.dockside.daemon.protocol.LocationChoice
import dev.dockside.daemon.protocol.Platform
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.android.AndroidDeviceProvider
import dev.dockside.device.ios.Devicectl
import dev.dockside.settings.AppPermission
import dev.dockside.settings.Appearance
import dev.dockside.settings.DeviceSettingsService
import dev.dockside.settings.PermissionAction
import dev.dockside.settings.TextSize
import java.io.File

/** The simulator and emulator settings of the JetBrains *Device Settings* popup (requests `deviceSettings.…`). */
class DeviceSettingsDomain(private val context: () -> DocksideContext) : Domain {
    private fun settings() = DeviceSettingsService.getInstance(context())

    private fun invalid(message: String): Nothing = throw RpcException(RpcErrors.INVALID_PARAMS, message)

    override fun register(connection: RpcConnection) {
        val p = DeviceSettingsProtocol
        connection.handle(p.capabilities) {
            val device = DeviceManager.getInstance(context()).selected.value?.takeIf { it.running }
            val ios = device?.platform == DevicePlatform.IOS
            DeviceSettingsCapabilities(
                platform = device?.let { Platform.valueOf(it.platform.name) },
                deviceId = device?.id,
                deviceName = device?.name,
                physicalIos = ios && Devicectl.isPhysical(device!!),
                androidPhone = !ios && device?.id?.startsWith(AndroidDeviceProvider.PHONE) == true,
                biometricName = if (ios) "Face ID" else "Fingerprint",
                locationPresets = DeviceSettingsService.LOCATION_PRESETS.map { LocationChoice(it.name, it.latitude, it.longitude) },
                textSizes = TextSize.entries.map { Choice(it.name, it.label) },
                permissions = AppPermission.entries.map { Choice(it.name, it.label) },
            )
        }
        connection.handle(p.setAppearance) { settings().setAppearance(Appearance.valueOf(it.appearance.name)); Empty }
        connection.handle(p.setTextSize) { q ->
            val size = TextSize.entries.firstOrNull { it.name == q.size } ?: invalid("Unknown text size ${q.size}.")
            settings().setTextSize(size); Empty
        }
        connection.handle(p.setIncreaseContrast) { settings().setIncreaseContrast(it.on); Empty }
        connection.handle(p.setCleanStatusBar) { settings().setCleanStatusBar(it.on); Empty }
        connection.handle(p.setLocale) { q ->
            val locale = q.locale.trim()
            if (!LOCALE.matches(locale)) invalid("Type a language tag such as fr-FR.")
            settings().setLocale(locale); Empty
        }
        connection.handle(p.resetLocale) { settings().resetLocale(); Empty }
        connection.handle(p.setLocation) { q ->
            if (q.latitude !in -90.0..90.0 || q.longitude !in -180.0..180.0) invalid("The position is out of range.")
            settings().setLocation(q.latitude, q.longitude); Empty
        }
        connection.handle(p.setPermission) { q ->
            val permission = AppPermission.entries.firstOrNull { it.name == q.permission } ?: invalid("Unknown permission ${q.permission}.")
            settings().setPermission(permission, PermissionAction.valueOf(q.action.name)); Empty
        }
        connection.handle(p.setBiometricEnrolled) { settings().setBiometricEnrolled(it.enrolled); Empty }
        connection.handle(p.biometricScan) { settings().biometricScan(it.match); Empty }
        connection.handle(p.paste) { q ->
            if (q.text.isEmpty()) invalid("The clipboard is empty.")
            settings().pasteToDevice(q.text); Empty
        }
        val clipboard = object : DeviceSettingsService.HostClipboard {
            override suspend fun read() = connection.request(EditorProtocol.readClipboard, Empty).text
            override suspend fun write(text: String) { connection.request(EditorProtocol.writeClipboard, ClipboardText(text)) }
        }
        connection.handle(p.edit, inOrder = true) { q ->
            val key = when (q.key) {
                EditShortcut.selectAll -> EditKey.SELECT_ALL
                EditShortcut.copy -> EditKey.COPY
                EditShortcut.cut -> EditKey.CUT
                EditShortcut.paste -> EditKey.PASTE
            }
            settings().edit(key, clipboard).let { EditedOnDevice(it.copied, it.problem) }
        }
        connection.handle(p.sendFiles) { q -> FilesSent(settings().sendFiles(q.paths.map(::File))) }
        connection.handle(p.readClipboard) { ClipboardText(settings().readClipboard()) }
        connection.handle(p.openUrl) { q ->
            val url = q.url.trim()
            if (!url.contains("://")) invalid("Type a URL with its scheme, such as https://example.com or expoapp://explore.")
            settings().openUrl(url); Empty
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {}

    private companion object {
        val LOCALE = Regex("^[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})*$")
    }
}
