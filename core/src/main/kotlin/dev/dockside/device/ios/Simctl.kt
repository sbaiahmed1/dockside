package dev.dockside.device.ios

import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.util.Cli
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Thin wrapper over `xcrun simctl`. */
object Simctl {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun isAvailable(): Boolean = Cli.run("xcrun", "simctl", "help", timeout = 20.seconds).ok

    suspend fun listDevices(): List<DeviceDescriptor> {
        val out = Cli.runOrThrow("xcrun", "simctl", "list", "devices", "available", "-j").stdout
        return parseDeviceList(out)
    }

    /** Parses `simctl list devices -j` output, keeping iOS runtimes only. */
    fun parseDeviceList(text: String): List<DeviceDescriptor> {
        val root = json.parseToJsonElement(text).jsonObject
        val devices = root["devices"]?.jsonObject ?: return emptyList()
        return devices.flatMap { (runtimeId, list) ->
            val version = runtimeVersion(runtimeId) ?: return@flatMap emptyList()
            list.jsonArray.mapNotNull { element ->
                val device = element.jsonObject
                if (device["isAvailable"]?.jsonPrimitive?.boolean == false) return@mapNotNull null
                DeviceDescriptor(
                    id = device.string("udid") ?: return@mapNotNull null,
                    name = device.string("name") ?: "Simulator",
                    platform = DevicePlatform.IOS,
                    osVersion = "iOS $version",
                    running = device.string("state") == "Booted",
                )
            }
        }.sortedWith(compareByDescending<DeviceDescriptor> { it.running }.thenByDescending { it.osVersion }.thenBy { it.name })
    }

    /** `com.apple.CoreSimulator.SimRuntime.iOS-27-2` -> `27.2`; null for non-iOS runtimes. */
    fun runtimeVersion(runtimeId: String): String? {
        val match = Regex("""SimRuntime\.iOS-(\d+)-(\d+)(?:-(\d+))?($|-)""").find(runtimeId) ?: return null
        val (major, minor, patch) = match.destructured
        return listOf(major, minor, patch).filter { it.isNotEmpty() }.joinToString(".")
    }

    suspend fun boot(udid: String) {
        val result = Cli.run("xcrun", "simctl", "boot", udid, timeout = 2.minutes)
        // "Unable to boot device in current state: Booted" is fine.
        if (!result.ok && !result.stderr.contains("current state: Booted")) {
            result.orThrow(listOf("xcrun", "simctl", "boot", udid))
        }
        Cli.runOrThrow("xcrun", "simctl", "bootstatus", udid, "-b", timeout = 5.minutes)
    }

    suspend fun shutdown(udid: String) {
        Cli.run("xcrun", "simctl", "shutdown", udid, timeout = 1.minutes)
    }

    /**
     * The screen as JPEG, at the simulator's resolution. Written to a file: Xcode 27's simctl writes `-`
     * as a file of that name in the working folder instead of to its output. [screen] is the ID of one of a foldable's.
     */
    suspend fun screenshotJpeg(udid: String, screen: Int? = null): ByteArray = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val file = java.io.File.createTempFile("dockside-screenshot", ".jpg")
        try {
            val display = listOfNotNull(screen?.let { "--display=$it" })
            Cli.runOrThrow("xcrun", "simctl", "io", udid, "screenshot", "--type=jpeg", *display.toTypedArray(), file.path, timeout = 15.seconds)
            file.readBytes().also { if (it.isEmpty()) error("simctl wrote no screenshot.") }
        } finally {
            file.delete()
        }
    }

    suspend fun openUrl(udid: String, url: String) {
        Cli.runOrThrow("xcrun", "simctl", "openurl", udid, url)
    }

    /**
     * The installed apps (not Apple's) that open links with [scheme]: when several do, iOS picks one
     * of them for `simctl openurl`, often not the app being developed.
     */
    suspend fun appsClaiming(udid: String, scheme: String): List<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val listed = Cli.run("xcrun", "simctl", "listapps", udid)
        if (!listed.ok) return@withContext emptyList()
        val file = java.io.File.createTempFile("dockside-apps", ".plist")
        try {
            file.writeBytes(listed.stdoutBytes)
            val json = Cli.run("plutil", "-convert", "json", "-o", "-", file.path)
            val apps = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(json.stdout) as JsonObject }.getOrNull() ?: return@withContext emptyList()
            apps.entries.filter { (_, info) -> (info as? JsonObject)?.string("ApplicationType") == "User" }.mapNotNull { (bundle, info) ->
                val path = (info as JsonObject).string("Path") ?: return@mapNotNull null
                val types = Cli.run("plutil", "-extract", "CFBundleURLTypes", "json", "-o", "-", "$path/Info.plist").takeIf { it.ok }?.stdout ?: return@mapNotNull null
                bundle.takeIf { urlSchemes(types).any { it.equals(scheme, ignoreCase = true) } }
            }
        } finally {
            file.delete()
        }
    }

    /** The schemes in an Info.plist's CFBundleURLTypes, as `plutil -extract … json` prints them. */
    internal fun urlSchemes(urlTypesJson: String): List<String> =
        runCatching { kotlinx.serialization.json.Json.parseToJsonElement(urlTypesJson) as kotlinx.serialization.json.JsonArray }.getOrNull().orEmpty()
            .flatMap { ((it as? JsonObject)?.get("CFBundleURLSchemes") as? kotlinx.serialization.json.JsonArray).orEmpty() }
            .mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }

    suspend fun install(udid: String, appPath: String) {
        Cli.runOrThrow("xcrun", "simctl", "install", udid, appPath, timeout = 5.minutes)
    }

    /**
     * Turns on what makes apps tell the accessibility API what they show, for those started from now on. Simulators
     * have it on, but XCUITest, and so Maestro, leaves it off when it is done: every app started after that looks
     * empty. A simulator that does not answer in a few seconds is taken to have it on.
     */
    suspend fun exposeApps(udid: String): Exposure = try {
        when {
            !isOff(Cli.run("xcrun", "simctl", "spawn", udid, "defaults", "read", ACCESSIBILITY, APPS_EXPOSED, timeout = 4.seconds)) -> Exposure.ON
            turnOn(udid) -> Exposure.TURNED_ON
            else -> Exposure.OFF
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // No reason not to start the app.
        Exposure.ON
    }

    private suspend fun turnOn(udid: String): Boolean = try {
        Cli.run("xcrun", "simctl", "spawn", udid, "defaults", "write", ACCESSIBILITY, APPS_EXPOSED, "-bool", "true", timeout = 4.seconds).ok
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** What [exposeApps] found: it was on, it was off and is on now, or it is off and cannot be turned on. */
    enum class Exposure { ON, TURNED_ON, OFF }

    /** Never set is on, as is a simulator that cannot be asked. */
    internal fun isOff(read: Cli.Result): Boolean = read.ok && read.stdout.trim() == "0"

    private const val ACCESSIBILITY = "com.apple.Accessibility"
    private const val APPS_EXPOSED = "ApplicationAccessibilityEnabled"

    suspend fun launch(udid: String, bundleId: String, args: List<String> = emptyList()) {
        Cli.run(listOf("xcrun", "simctl", "launch", "--terminate-running-process", udid, bundleId) + args, timeout = 2.minutes)
            .orThrow(listOf("xcrun", "simctl", "launch", udid, bundleId))
    }

    suspend fun terminate(udid: String, bundleId: String) {
        Cli.run("xcrun", "simctl", "terminate", udid, bundleId)
    }

    suspend fun isInstalled(udid: String, bundleId: String): Boolean =
        Cli.run("xcrun", "simctl", "get_app_container", udid, bundleId).ok

    /**
     * Writes a preference the app itself reads. An app reads the preferences in its own data
     * container: `defaults write <bundle id>` in the simulator writes a shared domain the app never
     * sees, so the container's plist is addressed by path (through the simulator's cfprefsd).
     */
    /** The app's own preferences file (in its data container), as `defaults` takes it. */
    private suspend fun appDefaultsDomain(udid: String, bundleId: String): String? =
        Cli.run("xcrun", "simctl", "get_app_container", udid, bundleId, "data").stdout.trim().takeIf { it.isNotEmpty() }?.let { "$it/Library/Preferences/$bundleId" }

    /** A value of the app's preferences, as `defaults read` prints it, or null. */
    suspend fun readAppDefault(udid: String, bundleId: String, key: String): String? {
        val domain = appDefaultsDomain(udid, bundleId) ?: return null
        return Cli.run("xcrun", "simctl", "spawn", udid, "defaults", "read", domain, key).takeIf { it.ok }?.stdout?.trim()
    }

    suspend fun deleteAppDefault(udid: String, bundleId: String, key: String) {
        val domain = appDefaultsDomain(udid, bundleId) ?: return
        Cli.run("xcrun", "simctl", "spawn", udid, "defaults", "delete", domain, key)
    }

    suspend fun writeAppDefault(udid: String, bundleId: String, key: String, vararg typeAndValues: String) {
        val container = Cli.run("xcrun", "simctl", "get_app_container", udid, bundleId, "data").stdout.trim()
        require(container.isNotEmpty()) { "$bundleId is not installed on the simulator." }
        Cli.run(listOf("xcrun", "simctl", "spawn", udid, "defaults", "write", "$container/Library/Preferences/$bundleId", key) + typeAndValues)
            .orThrow(listOf("defaults", "write", bundleId, key))
    }

    suspend fun spawn(udid: String, vararg command: String): Cli.Result =
        Cli.run(listOf("xcrun", "simctl", "spawn", udid) + command)

    suspend fun ui(udid: String, vararg args: String) {
        Cli.runOrThrow("xcrun", "simctl", "ui", udid, *args)
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.content
}
