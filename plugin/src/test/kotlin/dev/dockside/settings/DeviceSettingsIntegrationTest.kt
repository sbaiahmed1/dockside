package dev.dockside.settings

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.getInstance
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import dev.dockside.project.RunState
import dev.dockside.ide.DocksideSettings
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.util.Cli
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Applies every device setting Dockside offers to `examples/expo-app` and reads each one back: from
 * the app itself where the setting is about the app (through the expo-location,
 * expo-notifications and expo-local-authentication native modules), otherwise from the device.
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1` (see AppRunnerIntegrationTest).
 */
class DeviceSettingsIntegrationTest : BasePlatformTestCase() {
    private val settings get() = DeviceSettingsService.getInstance(project)
    private val bridge get() = RuntimeBridge.getInstance(project)

    fun testSettingsTakeEffect() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        DocksideSettings.getInstance(project).state.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        DocksideSettings.getInstance(project).state.metroPort = 8098
        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        println("Checking device settings on ${device.name} (${device.platform})")
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }
        DebugService.getInstance(project).autoAttach = false
        val runner = AppRunner.getInstance(project)
        val metro = MetroService.getInstance(project)
        val checked = mutableListOf<String>()
        try {
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue("run: ${runner.state.value}\n${runner.lastBuildOutput}", runner.state.value is RunState.Launched)
            awaitApp()
            val appId = runner.identity!!.idFor(platform)!!
            if (platform == DevicePlatform.IOS) checkIos(device.id, appId, checked) else checkAndroid(appId, checked)
            println("Device settings verified: $checked")
        } finally {
            println("Checked before the end: $checked")
            metro.stop()
        }
    }

    private fun checkIos(udid: String, appId: String, checked: MutableList<String>) = runBlocking {
        suspend fun ui(what: String) = Cli.run("xcrun", "simctl", "ui", udid, what).stdout.trim()
        settings.setTextSize(TextSize.XL)
        assertEquals("extra-extra-large", ui("content_size")); checked += "text size"
        settings.setTextSize(TextSize.M)
        settings.setIncreaseContrast(true)
        assertEquals("enabled", ui("increase_contrast")); checked += "contrast"
        settings.setIncreaseContrast(false)
        settings.setCleanStatusBar(true)
        assertTrue(Cli.run("xcrun", "simctl", "status_bar", udid, "list").stdout.contains("9:41")); checked += "status bar"
        settings.setCleanStatusBar(false)
        // The Mac's clipboard, which DeviceHub also mirrors into the simulator: reading it does not
        // change it.
        val mac = Cli.run("pbpaste").stdout
        if (mac.isNotBlank()) {
            settings.pasteToDevice(mac)
            kotlinx.coroutines.delay(500)
            assertEquals("simulator clipboard", mac.trim(), Cli.run("xcrun", "simctl", "pbpaste", udid).stdout.trim())
            checked += "clipboard"
        } else {
            println("The Mac clipboard holds no text; skipping the clipboard check")
        }

        // Camera: stored in the simulator's TCC database (2 allowed, 0 denied, no row: ask).
        val tcc = File(Cli.run("xcrun", "simctl", "getenv", udid, "HOME").stdout.trim(), "Library/TCC/TCC.db").path
        suspend fun camera() = Cli.run("sqlite3", tcc, "select auth_value from access where service='kTCCServiceCamera' and client='$appId';").stdout.trim()
        settings.setPermission(AppPermission.CAMERA, PermissionAction.GRANT); assertEquals("2", camera())
        settings.setPermission(AppPermission.CAMERA, PermissionAction.REVOKE); assertEquals("0", camera())
        settings.setPermission(AppPermission.CAMERA, PermissionAction.RESET); assertEquals("", camera())
        checked += "camera permission"
        awaitApp() // permission changes end the app

        // Location permission and simulated location, as the app sees them.
        settings.setPermission(AppPermission.LOCATION, PermissionAction.GRANT)
        awaitApp()
        assertEquals("granted", app("expo.modules.ExpoLocation.getForegroundPermissionsAsync()").str("status"))
        checkLocation(48.8566, 2.3522)
        checkLocation(35.6764, 139.6500)
        checked += "location permission"; checked += "location"
        settings.setPermission(AppPermission.LOCATION, PermissionAction.REVOKE)
        awaitApp()
        assertEquals("denied", app("expo.modules.ExpoLocation.getForegroundPermissionsAsync()").str("status"))

        // Face ID: enrollment, then a matching and a failing scan answering a prompt from the app.
        val auth = "expo.modules.ExpoLocalAuthentication"
        settings.setBiometricEnrolled(true)
        waitFor { app("$auth.isEnrolledAsync()") == JsonPrimitive(true) }
        assertEquals(JsonPrimitive(true), app("$auth.isEnrolledAsync()")); checked += "Face ID enrolled"
        assertEquals("success=true", scanResult(match = true)); checked += "Face ID match"
        assertTrue(scanResult(match = false).startsWith("not recognized")); checked += "Face ID no match"
        settings.setBiometricEnrolled(false)
        waitFor { app("$auth.isEnrolledAsync()") == JsonPrimitive(false) }
        assertEquals(JsonPrimitive(false), app("$auth.isEnrolledAsync()")); checked += "Face ID unenrolled"

        // Notifications, as the app sees them (last: each change restarts the simulator, and
        // biometrics are not available right after a boot).
        val notifications = "expo.modules.ExpoNotificationPermissionsModule.getPermissionsAsync()"
        settings.setPermission(AppPermission.NOTIFICATIONS, PermissionAction.GRANT)
        awaitApp(relaunch = true)
        assertEquals("granted", app(notifications).str("status"))
        settings.setPermission(AppPermission.NOTIFICATIONS, PermissionAction.REVOKE)
        awaitApp(relaunch = true)
        assertEquals("denied", app(notifications).str("status"))
        settings.setPermission(AppPermission.NOTIFICATIONS, PermissionAction.RESET)
        awaitApp(relaunch = true)
        assertEquals("undetermined", app(notifications).str("status"))
        checked += "notifications permission"

        // Locale, as the app sees it after the relaunch.
        val languages = "globalThis.nativeModuleProxy.SettingsManager.getConstants().settings.AppleLanguages"
        settings.setLocale("fr-FR")
        awaitApp(relaunch = true)
        waitFor { app(languages).toString().contains("fr-FR") }
        assertTrue("app languages: ${app(languages)}", app(languages).toString().startsWith("[\"fr-FR\""))
        checked += "locale"
        settings.setLocale("en-US")
        awaitApp(relaunch = true)
        assertTrue("app languages: ${app(languages)}", app(languages).toString().startsWith("[\"en-US\""))
    }

    private fun checkAndroid(appId: String, checked: MutableList<String>) = runBlocking {
        val device = DeviceManager.getInstance(project).selected.value!!
        val adb = DeviceManager.getInstance(project).android.adbFor(device)!!
        settings.setTextSize(TextSize.XL)
        assertEquals("1.3", adb.shell("settings", "get", "system", "font_scale").stdout.trim()); checked += "font scale"
        settings.setTextSize(TextSize.M)
        settings.setAppearance(Appearance.DARK)
        assertTrue(adb.shell("cmd", "uimode", "night").stdout.contains("yes")); checked += "dark mode"
        settings.setAppearance(Appearance.LIGHT)

        // Status bar: the clock System UI shows.
        settings.setCleanStatusBar(true)
        waitFor { statusBarClock(adb) == "9:41" }
        assertEquals("9:41", statusBarClock(adb)); checked += "status bar"
        settings.setCleanStatusBar(false)
        waitFor { statusBarClock(adb) != "9:41" }
        assertTrue(statusBarClock(adb) != "9:41")
        adb.shell("monkey", "-p", appId, "-c", "android.intent.category.LAUNCHER", "1")
        awaitApp()

        // Camera permission: grant, deny, back to "ask".
        suspend fun cameraState() = Regex("""android\.permission\.CAMERA: granted=(\w+), flags=\[([^\]]*)]""")
            .find(adb.shell("dumpsys", "package", appId).stdout)?.let { "granted=${it.groupValues[1]} flags=${it.groupValues[2].trim()}" }
        settings.setPermission(AppPermission.CAMERA, PermissionAction.GRANT)
        assertTrue(cameraState().orEmpty().startsWith("granted=true"))
        settings.setPermission(AppPermission.CAMERA, PermissionAction.REVOKE)
        assertTrue(cameraState().orEmpty().let { it.startsWith("granted=false") && "USER_SET" in it })
        settings.setPermission(AppPermission.CAMERA, PermissionAction.RESET)
        assertTrue(cameraState().orEmpty().let { it.startsWith("granted=false") && "USER_SET" !in it })
        checked += "camera permission"

        // Location permission and emulated location, as the app sees them.
        settings.setPermission(AppPermission.LOCATION, PermissionAction.GRANT)
        awaitApp()
        assertEquals("granted", app("expo.modules.ExpoLocation.getForegroundPermissionsAsync()").str("status"))
        checkLocation(48.8566, 2.3522)
        checkLocation(35.6764, 139.6500)
        checked += "location permission"; checked += "location"

        // Notifications, as the app sees them.
        val notifications = "expo.modules.ExpoNotificationPermissionsModule.getPermissionsAsync()"
        settings.setPermission(AppPermission.NOTIFICATIONS, PermissionAction.GRANT)
        awaitApp()
        assertEquals("granted", app(notifications).str("status"))
        settings.setPermission(AppPermission.NOTIFICATIONS, PermissionAction.REVOKE)
        awaitApp()
        assertEquals("denied", app(notifications).str("status"))
        checked += "notifications permission"

        // Fingerprint: enrollment, then a matching and a failing touch answering a prompt from the app.
        val auth = "expo.modules.ExpoLocalAuthentication"
        settings.setBiometricEnrolled(true)
        awaitApp()
        waitFor { app("$auth.isEnrolledAsync()") == JsonPrimitive(true) }
        assertEquals(JsonPrimitive(true), app("$auth.isEnrolledAsync()")); checked += "fingerprint enrolled"
        assertEquals("success=true", scanResult(match = true)); checked += "fingerprint match"
        assertTrue(scanResult(match = false).startsWith("not recognized")); checked += "fingerprint no match"
        awaitApp()
        settings.setBiometricEnrolled(false)
        assertEquals("no fingerprint left enrolled", 0, AndroidFingerprint.enrolledCount(adb))
        assertTrue("screen lock removed", adb.shell("locksettings", "get-disabled").stdout.contains("false").not() ||
            !adb.shell("dumpsys", "window").stdout.contains("isKeyguardShowing=true"))
        checked += "fingerprint unenrolled"

        settings.setLocale("fr-FR")
        assertTrue(adb.shell("cmd", "locale", "get-app-locales", appId).stdout.contains("fr-FR")); checked += "locale"
        settings.setLocale("en-US")
        awaitApp()
    }

    /** Sets a location and checks the app's own position reading. */
    private suspend fun checkLocation(latitude: Double, longitude: Double) {
        settings.setLocation(latitude, longitude)
        var position: kotlinx.serialization.json.JsonElement? = null
        var lastError: Throwable? = null
        waitFor(timeoutMs = 45_000) {
            position = runCatching { app("expo.modules.ExpoLocation.getCurrentPositionAsync({ accuracy: 6, mayShowUserSettingsDialog: false })") }
                .onFailure { lastError = it }.getOrNull()
            val coords = position.obj("coords")
            coords != null && kotlin.math.abs(coords.number("latitude") - latitude) < 0.01 && kotlin.math.abs(coords.number("longitude") - longitude) < 0.01
        }
        val coords = position.obj("coords")
        assertNotNull("app position: $position; last error: ${lastError?.message}", coords)
        assertEquals("latitude: $position", latitude, coords!!.number("latitude"), 0.01)
        assertEquals("longitude: $position", longitude, coords.number("longitude"), 0.01)
    }

    /**
     * Starts a biometric prompt in the app and answers it from the IDE. A matching scan resolves the
     * prompt; after a failing one the system keeps it open for a retry (as on a device), so the
     * outcome must still be pending; the prompt is then dismissed with Home.
     */
    private suspend fun scanResult(match: Boolean): String {
        bridge.evaluate(
            "globalThis.__docksideAuth = 'pending'; expo.modules.ExpoLocalAuthentication.authenticateAsync({ promptMessage: 'Dockside check', disableDeviceFallback: true, cancelLabel: 'Cancel', requireConfirmation: false })" +
                ".then(r => { globalThis.__docksideAuth = 'success=' + r.success + (r.error ? ' error=' + r.error : '') }, e => { globalThis.__docksideAuth = 'error=' + e.message }); 1",
        )
        kotlinx.coroutines.delay(2500) // the prompt appears
        saveFrame("biometric-${if (match) "match" else "nomatch"}-before")
        settings.biometricScan(match)
        kotlinx.coroutines.delay(1000)
        saveFrame("biometric-${if (match) "match" else "nomatch"}-after")
        suspend fun outcome() = bridge.evaluate("globalThis.__docksideAuth")?.jsonPrimitive?.content ?: "pending"
        val result = if (match) {
            // A scan with no prompt on screen yet is ignored: repeat it until the prompt answers.
            var value = outcome()
            for (attempt in 1..8) {
                if (value != "pending") break
                kotlinx.coroutines.delay(1500)
                value = outcome()
                if (value == "pending") settings.biometricScan(true)
            }
            waitFor { value = outcome(); value != "pending" }
            value
        } else {
            kotlinx.coroutines.delay(3000)
            val afterScan = outcome()
            assertEquals("a failed scan leaves the prompt waiting for a retry", "pending", afterScan)
            // Close the prompt by restarting the app.
            val device = DeviceManager.getInstance(project).selected.value!!
            val app = AppRunner.getInstance(project).identity!!.idFor(device.platform)!!
            if (device.platform == DevicePlatform.IOS) {
                Cli.run("xcrun", "simctl", "terminate", device.id, app)
                Cli.run("xcrun", "simctl", "launch", device.id, app)
            } else {
                val adb = DeviceManager.getInstance(project).android.adbFor(device)!!
                adb.shell("am", "force-stop", app)
                adb.shell("monkey", "-p", app, "-c", "android.intent.category.LAUNCHER", "1")
            }
            awaitApp()
            "not recognized (prompt kept open for a retry)"
        }
        println("Biometric ${if (match) "match" else "no match"}: $result")
        return result
    }

    private fun saveFrame(name: String) {
        val frame = DeviceManager.getInstance(project).session.value?.frames?.value ?: return
        val dir = File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }
        javax.imageio.ImageIO.write(frame.image, "png", File(dir, "$name.png"))
    }

    /** Evaluates a promise-returning expression in the app and returns its JSON value. */
    private suspend fun app(expression: String): kotlinx.serialization.json.JsonElement? {
        bridge.evaluate(
            "globalThis.__docksideProbe = undefined; Promise.resolve().then(() => ($expression))" +
                ".then(v => { globalThis.__docksideProbe = JSON.stringify(v === undefined ? null : v) }, e => { globalThis.__docksideProbe = JSON.stringify({ error: String(e && e.message || e) }) }); 1",
        )
        var raw: String? = null
        waitFor(timeoutMs = 30_000) { raw = runCatching { bridge.evaluate("globalThis.__docksideProbe")?.jsonPrimitive?.content }.getOrNull(); raw != null }
        if (raw == null) fail("$expression did not settle within 30 s")
        val value = raw?.let { dev.dockside.cdp.CdpClient.json.parseToJsonElement(it) }
        (value as? kotlinx.serialization.json.JsonObject)?.get("error")?.let { fail("$expression failed in the app: $it") }
        return value
    }

    /** Waits for the app to be connected again (permission changes and locale changes restart it). */
    private fun awaitApp(relaunch: Boolean = false) {
        val runner = AppRunner.getInstance(project)
        waitUntil(120_000) { !runner.isRunning }
        if (relaunch) waitUntil(5_000) { false }
        waitUntil(90_000) {
            bridge.state.value is BridgeState.Connected &&
                runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong")
        }
        if (bridge.state.value !is BridgeState.Connected) {
            // The app was ended (as iOS does on some permission changes): start it again.
            runner.run()
            waitUntil(120_000) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            waitUntil(90_000) { runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
        }
        assertEquals("app connected", JsonPrimitive("pong"), runBlocking { bridge.call("ping") })
    }

    /** The clock System UI shows, read on the (static) home screen: apps may hide the status bar. */
    private suspend fun statusBarClock(adb: dev.dockside.device.android.Adb): String? {
        adb.shell("input", "keyevent", "3")
        kotlinx.coroutines.delay(1500)
        adb.shell("uiautomator", "dump", "--windows", "/sdcard/dockside-ui.xml")
        val dump = adb.shell("cat", "/sdcard/dockside-ui.xml").stdout
        return Regex("""text="([^"]*)"[^>]*resource-id="com\.android\.systemui:id/clock"""").find(dump)?.groupValues?.get(1)
    }

    private fun kotlinx.serialization.json.JsonElement?.obj(name: String): kotlinx.serialization.json.JsonElement? =
        (this as? kotlinx.serialization.json.JsonObject)?.get(name)

    private fun kotlinx.serialization.json.JsonElement?.str(name: String): String? =
        ((this as? kotlinx.serialization.json.JsonObject)?.get(name) as? JsonPrimitive)?.content

    private fun kotlinx.serialization.json.JsonElement.number(name: String): Double =
        ((this as kotlinx.serialization.json.JsonObject)[name] as JsonPrimitive).content.toDouble()

    private suspend fun waitFor(timeoutMs: Long = 20_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return
            kotlinx.coroutines.delay(500)
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
