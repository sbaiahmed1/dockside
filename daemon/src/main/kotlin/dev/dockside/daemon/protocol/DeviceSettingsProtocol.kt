package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class AppearanceMode { @SerialName("LIGHT") LIGHT, @SerialName("DARK") DARK }

enum class PermissionChange { @SerialName("GRANT") GRANT, @SerialName("REVOKE") REVOKE, @SerialName("RESET") RESET }

@Serializable
data class Choice(val id: String, val label: String)

@Serializable
data class LocationChoice(val name: String, val latitude: Double, val longitude: Double)

/**
 * What the selected device offers. [physicalIos]: a cabled iPhone, where only links can be opened (Apple's tools
 * change settings on simulators only). [androidPhone]: no fingerprint (the emulator's `adb emu finger` only).
 * [platform] is null with no running device selected.
 */
@Serializable
data class DeviceSettingsCapabilities(
    val platform: Platform? = null,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val physicalIos: Boolean,
    val androidPhone: Boolean,
    val biometricName: String,
    val locationPresets: List<LocationChoice>,
    val textSizes: List<Choice>,
    val permissions: List<Choice>,
)

@Serializable data class SetAppearance(val appearance: AppearanceMode)

/** [size] is a `textSizes` id: XS, S, M, L, XL, XXL or A11Y. */
@Serializable data class SetTextSize(val size: String)

@Serializable data class Toggle(val on: Boolean)

/** A BCP 47 tag such as `fr-FR`; the app restarts to use it. */
@Serializable data class SetLocale(val locale: String)

@Serializable data class SetLocation(val latitude: Double, val longitude: Double)

/** [permission] is a `permissions` id such as CAMERA. */
@Serializable data class SetPermission(val permission: String, val action: PermissionChange)

@Serializable data class SetEnrolled(val enrolled: Boolean)

@Serializable data class BiometricScan(val match: Boolean)

@Serializable data class PasteText(val text: String)

/** The text on the device's clipboard; empty when it holds none. */
@Serializable data class ClipboardText(val text: String)

@Serializable data class OpenUrl(val url: String)

@Serializable enum class EditShortcut { selectAll, copy, cut, paste }

/** A clipboard shortcut pressed on the device view. The daemon asks for the clipboard when it needs it (`editor.readClipboard`). */
@Serializable data class EditOnDevice(val key: EditShortcut)

/** [copied]: how many characters the app put on the editor's clipboard; [problem]: what went wrong. Neither after another shortcut that worked. */
@Serializable data class EditedOnDevice(val copied: Int? = null, val problem: String? = null)

/** Files of this Mac, by their absolute paths. */
@Serializable data class FilesToSend(val paths: List<String>)

/** [where] they went, to show: "Added cat.png to Photos." */
@Serializable data class FilesSent(val where: String)

/** The JetBrains *Device Settings* popup (requests `deviceSettings.…`); each applies at once, a failure is an error. */
object DeviceSettingsProtocol {
    val capabilities = Method("deviceSettings.capabilities", EMPTY, DeviceSettingsCapabilities.serializer())
    val setAppearance = Method("deviceSettings.setAppearance", SetAppearance.serializer(), EMPTY)
    val setTextSize = Method("deviceSettings.setTextSize", SetTextSize.serializer(), EMPTY)
    val setIncreaseContrast = Method("deviceSettings.setIncreaseContrast", Toggle.serializer(), EMPTY)
    val setCleanStatusBar = Method("deviceSettings.setCleanStatusBar", Toggle.serializer(), EMPTY)
    val setLocale = Method("deviceSettings.setLocale", SetLocale.serializer(), EMPTY)
    val resetLocale = Method("deviceSettings.resetLocale", EMPTY, EMPTY)
    val setLocation = Method("deviceSettings.setLocation", SetLocation.serializer(), EMPTY)
    val setPermission = Method("deviceSettings.setPermission", SetPermission.serializer(), EMPTY)
    val setBiometricEnrolled = Method("deviceSettings.setBiometricEnrolled", SetEnrolled.serializer(), EMPTY)
    val biometricScan = Method("deviceSettings.biometricScan", BiometricScan.serializer(), EMPTY)
    val paste = Method("deviceSettings.paste", PasteText.serializer(), EMPTY)
    val openUrl = Method("deviceSettings.openUrl", OpenUrl.serializer(), EMPTY)
    val readClipboard = Method("deviceSettings.readClipboard", EMPTY, ClipboardText.serializer())

    val edit = Method("deviceSettings.edit", EditOnDevice.serializer(), EditedOnDevice.serializer())
    val sendFiles = Method("deviceSettings.sendFiles", FilesToSend.serializer(), FilesSent.serializer())

    val all = listOf(
        capabilities, setAppearance, setTextSize, setIncreaseContrast, setCleanStatusBar, setLocale, resetLocale,
        setLocation, setPermission, setBiometricEnrolled, biometricScan, paste, openUrl, readClipboard, edit, sendFiles,
    )
}
