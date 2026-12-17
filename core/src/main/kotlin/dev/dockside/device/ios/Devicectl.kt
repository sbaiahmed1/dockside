package dev.dockside.device.ios

import dev.dockside.cdp.CdpClient
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.util.Cli
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Physical iPhones and iPads through Xcode's devicectl (USB or network, paired with this Mac). */
object Devicectl {
    /** Device ids of physical devices: "device:" and the UDID. */
    const val PREFIX = "device:"

    fun udid(device: DeviceDescriptor) = device.id.removePrefix(PREFIX)

    fun isPhysical(device: DeviceDescriptor) = device.id.startsWith(PREFIX)

    private suspend fun json(vararg args: String): JsonObject? {
        val out = File.createTempFile("devicectl", ".json")
        try {
            Cli.run(listOf("xcrun", "devicectl") + args + listOf("--json-output", out.path), 60.seconds)
            return runCatching { CdpClient.json.parseToJsonElement(out.readText()).jsonObject }.getOrNull()
        } finally {
            out.delete()
        }
    }

    /** Paired iPhones and iPads; [DeviceDescriptor.running] when reachable now. */
    suspend fun list(): List<DeviceDescriptor> = parse(json("list", "devices"))

    fun parse(root: JsonObject?): List<DeviceDescriptor> {
        val devices = root?.get("result")?.jsonObject?.get("devices")?.jsonArray ?: return emptyList()
        return devices.mapNotNull { element ->
            val d = element.jsonObject
            fun str(group: String, key: String) = (d[group] as? JsonObject)?.get(key)?.jsonPrimitive?.contentOrNull
            if (str("hardwareProperties", "reality") != "physical") return@mapNotNull null
            val type = str("hardwareProperties", "deviceType") ?: return@mapNotNull null
            if (type != "iPhone" && type != "iPad") return@mapNotNull null
            val udid = str("hardwareProperties", "udid") ?: return@mapNotNull null
            val connected = str("connectionProperties", "tunnelState") == "connected" || str("connectionProperties", "transportType") == "wired"
            DeviceDescriptor(
                id = PREFIX + udid,
                name = str("deviceProperties", "name") ?: type,
                platform = DevicePlatform.IOS,
                osVersion = "iOS ${str("deviceProperties", "osVersionNumber") ?: ""} · physical",
                running = connected,
            )
        }
    }

    suspend fun install(device: DeviceDescriptor, appPath: String) {
        Cli.runOrThrow("xcrun", "devicectl", "device", "install", "app", "--device", udid(device), appPath, timeout = 10.minutes)
    }

    /** Launches [bundleId]; with [terminateExisting] false a running app is brought forward and given [url] instead. */
    suspend fun launch(device: DeviceDescriptor, bundleId: String, args: List<String> = emptyList(), url: String? = null, terminateExisting: Boolean = true) {
        // `--` ends devicectl's options: the app's own arguments (`-RCT_jsLocation …`) would otherwise be read as devicectl's.
        Cli.runOrThrow(*(launchCommand(udid(device), bundleId, args, url, terminateExisting)).toTypedArray(), timeout = 2.minutes)
    }

    fun launchCommand(udid: String, bundleId: String, args: List<String>, url: String?, terminateExisting: Boolean): List<String> {
        val open = if (url != null) listOf("--payload-url", url) else emptyList()
        val terminate = if (terminateExisting) listOf("--terminate-existing") else emptyList()
        return listOf("xcrun", "devicectl", "device", "process", "launch", "--device", udid) + terminate + open + "--" + bundleId + args
    }

    suspend fun isInstalled(device: DeviceDescriptor, bundleId: String): Boolean {
        val apps = json("device", "info", "apps", "--device", udid(device), "--bundle-id", bundleId)?.get("result")?.jsonObject?.get("apps")?.jsonArray
        return apps != null && apps.isNotEmpty()
    }

    /**
     * This Mac's address on the local network: a device reaches the bundler there. A VPN's tunnel
     * (point to point, such as utun) also has a private address, which the device cannot reach.
     */
    fun macAddress(): String? = java.net.NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
}
