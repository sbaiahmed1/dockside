package dev.dockside.settings

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.CdpClient
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.project.RunState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.util.Cli
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Push notifications and deep links sent to the app, with saved presets. iOS: a real APNs payload
 * through `simctl push`. Android: emulators cannot receive pushes without Firebase, so the
 * notification is delivered inside the app through expo-notifications (its received handlers run);
 * apps without it get a system notification only.
 */
@Service(Service.Level.PROJECT)
class PushService(private val project: Project) {
    @Serializable
    data class Preset(val name: String, val kind: String, val title: String = "", val body: String = "", val data: String = "{}", val url: String = "")

    /** How a notification was delivered. */
    /** [notAllowed]: the device refused because the app may not show notifications (iOS simulator). */
    data class Sent(val ok: Boolean, val how: String, val notAllowed: Boolean = false)

    fun presets(): List<Preset> = runCatching {
        PropertiesComponent.getInstance(project).getValue(KEY)?.let { json.decodeFromString<List<Preset>>(it) }
    }.getOrNull() ?: defaults()

    fun savePresets(presets: List<Preset>) = PropertiesComponent.getInstance(project).setValue(KEY, json.encodeToString(presets))

    /** A link and a notification to start with: the app's scheme and its routes. */
    private fun defaults(): List<Preset> {
        val scheme = scheme()
        return listOfNotNull(
            scheme?.let { Preset("Open the home screen", "link", url = "$it://") },
            Preset("Order shipped", "push", title = "Order shipped", body = "Your order is on its way.", data = """{"orderId": "42"}"""),
        )
    }

    /** The app's URL scheme (app.json expo.scheme). */
    fun scheme(): String? {
        val root = (AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project))?.root ?: return null
        return runCatching {
            val app = CdpClient.json.parseToJsonElement(File(root, "app.json").readText()).jsonObject
            ((app["expo"] as? JsonObject ?: app)["scheme"] as? JsonPrimitive)?.contentOrNull
        }.getOrNull()
    }

    suspend fun openLink(url: String) = DeviceSettingsService.getInstance(project).openUrl(url)

    suspend fun sendNotification(title: String, body: String, data: String = "{}"): Sent {
        val device = DeviceManager.getInstance(project).selected.value ?: return Sent(false, "No device selected")
        val appId = (AppRunner.getInstance(project).state.value as? RunState.Launched)?.appId ?: AppRunner.getInstance(project).identity?.idFor(device.platform)
            ?: return Sent(false, "The app's id is not known: run it first")
        val extra = runCatching { CdpClient.json.parseToJsonElement(data.ifBlank { "{}" }).jsonObject }.getOrElse { return Sent(false, "The data is not a JSON object") }
        return when (device.platform) {
            DevicePlatform.IOS -> {
                val payload = buildJsonObject {
                    put("aps", buildJsonObject {
                        put("alert", buildJsonObject { put("title", title); put("body", body) })
                        put("sound", "default")
                    })
                    // expo-notifications reads the data from "body" (Expo's push format) and top-level keys.
                    put("body", extra)
                    extra.forEach { (k, v) -> put(k, v) }
                }
                val file = File.createTempFile("dockside-push", ".apns").apply { writeText(payload.toString()); deleteOnExit() }
                val result = Cli.run("xcrun", "simctl", "push", device.id, appId, file.path, timeout = 60.seconds)
                val error = result.stderr.ifBlank { result.stdout }.trim()
                when {
                    result.ok -> Sent(true, "APNs payload sent with simctl push")
                    // iOS still hands the payload to the app while it is open (its listeners run); it only
                    // refuses to keep it in Notification Center and to show a banner.
                    "not authorized" in error -> Sent(
                        true,
                        "delivered to the app if it is open, but iOS does not show it: the app is not allowed to show notifications on this simulator.",
                        notAllowed = true,
                    )
                    else -> Sent(false, error)
                }
            }
            DevicePlatform.ANDROID -> {
                val raw = runCatching {
                    RuntimeBridge.getInstance(project).callAsync("localNotification", buildJsonObject { put("title", title); put("body", body); put("data", extra) }, timeoutMillis = 15_000)
                }.getOrNull() as? JsonObject
                if ((raw?.get("ok") as? JsonPrimitive)?.contentOrNull == "true") return Sent(true, "Delivered in the app through expo-notifications (emulators cannot receive real pushes)")
                val adb = DeviceManager.getInstance(project).android.adbFor(device) ?: return Sent(false, "No adb")
                val posted = adb.shell("cmd", "notification", "post", "-S", "bigtext", "-t", title, "dockside", body)
                Sent(posted.ok, "Shown as a system notification (the app has no expo-notifications: its handlers do not run)")
            }
        }
    }

    companion object {
        private const val KEY = "dockside.push.presets"
        private val json = Json { ignoreUnknownKeys = true }

        fun getInstance(project: Project): PushService = project.service()
    }
}
