package dev.dockside.cdp

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A debuggable JS runtime advertised by Metro's inspector proxy (`/json/list`). */
data class InspectorTarget(
    val id: String,
    val title: String,
    val description: String,
    val appId: String?,
    val deviceName: String?,
    val webSocketUrl: String,
    val logicalDeviceId: String?,
    val supportsMultipleDebuggers: Boolean,
    val nativePageReloads: Boolean,
)

object InspectorTargets {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build()

    suspend fun list(port: Int): List<InspectorTarget> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/json/list")).timeout(Duration.ofSeconds(3)).GET().build()
        val body = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await().body()
        return parse(body)
    }

    fun parse(body: String): List<InspectorTarget> {
        val array = runCatching { CdpClient.json.parseToJsonElement(body).jsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val rn = o["reactNative"] as? JsonObject
            val caps = rn?.get("capabilities") as? JsonObject
            InspectorTarget(
                id = o["id"].str() ?: return@mapNotNull null,
                title = o["title"].str().orEmpty(),
                description = o["description"].str().orEmpty(),
                appId = o["appId"].str(),
                deviceName = o["deviceName"].str(),
                webSocketUrl = o["webSocketDebuggerUrl"].str() ?: return@mapNotNull null,
                logicalDeviceId = rn?.get("logicalDeviceId").str(),
                supportsMultipleDebuggers = caps?.flag("supportsMultipleDebuggers") ?: false,
                nativePageReloads = caps?.flag("nativePageReloads") ?: false,
            )
        }
    }

    /**
     * Picks the target for an app on a device: matching app id (when known) and [onDevice] (when
     * given), preferring modern (`nativePageReloads`) pages and the most recently registered one.
     * Several devices can run the same app against one bundler, so with a device given, a target
     * on another device is never chosen.
     */
    fun choose(targets: List<InspectorTarget>, appId: String?, onDevice: ((InspectorTarget) -> Boolean)? = null): InspectorTarget? {
        val forApp = targets.filter { appId == null || it.appId == null || it.appId.equals(appId, ignoreCase = true) }
        val forDevice = if (onDevice == null) forApp else forApp.filter(onDevice)
        val modern = forDevice.filter { it.nativePageReloads }.ifEmpty { forDevice }
        return modern.lastOrNull()
    }

    /**
     * Whether a target runs on a device. Metro reports simulators by name ("iPhone 18 Pro") and
     * Android devices by model ("sdk_gphone64_arm64 - 17 - API 37"), in `deviceName` and the title.
     */
    fun runsOn(target: InspectorTarget, simulatorName: String?, androidModel: String?): Boolean = when {
        simulatorName != null -> target.deviceName == simulatorName || target.title.endsWith("($simulatorName)")
        androidModel != null -> target.deviceName?.startsWith(androidModel) == true || target.title.contains(androidModel)
        else -> true
    }

    /**
     * Picks the target for an app on a physical iPhone or iPad named [deviceName]. Since iOS 16 an
     * app reads the device's name as only "iPhone" or "iPad" (the name it was given needs an
     * entitlement), and Metro reports that. A target with the device's own name comes first; one
     * with only "iPhone" or "iPad" says nothing of which device it is, so it is taken only when
     * [alone]: no other physical device is connected. No simulator has either name.
     */
    fun chooseOnPhysicalIos(targets: List<InspectorTarget>, appId: String?, deviceName: String, alone: Boolean): InspectorTarget? =
        choose(targets, appId) { runsOn(it, deviceName, null) }
            ?: if (alone) choose(targets, appId) { t -> IOS_FAMILIES.any { runsOn(t, it, null) } } else null

    private val IOS_FAMILIES = listOf("iPhone", "iPad")

    private fun JsonObject.flag(key: String): Boolean = runCatching { this[key]?.jsonPrimitive?.boolean }.getOrNull() ?: false
}
