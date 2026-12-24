package dev.dockside.settings

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.NoticeAction
import dev.dockside.core.host.NoticeLevel
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.core.host.docksideLogger
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.DeviceSession
import dev.dockside.device.EditKey
import dev.dockside.device.KeyInput
import dev.dockside.device.android.Adb
import dev.dockside.project.AppRunner
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.util.Cli
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class Appearance { LIGHT, DARK }

/** Text size steps, mapped to iOS content-size categories and Android font scales. */
enum class TextSize(val label: String, val iosCategory: String, val androidScale: String) {
    XS("Extra small", "extra-small", "0.85"),
    S("Small", "small", "0.9"),
    M("Default", "large", "1.0"),
    L("Large", "extra-large", "1.15"),
    XL("Extra large", "extra-extra-large", "1.3"),
    XXL("Huge", "extra-extra-extra-large", "1.5"),
    A11Y("Accessibility XL", "accessibility-extra-large", "2.0"),
}

/** Runtime permissions that can be set from the IDE, with their iOS service and Android permission names. */
enum class AppPermission(val label: String, val iosService: String?, val androidPermissions: List<String>) {
    // `camera` is accepted by simctl privacy although its help does not list it. Notifications are
    // not a TCC service on iOS; they are handled separately (see setIosNotifications).
    CAMERA("Camera", "camera", listOf("android.permission.CAMERA")),
    MICROPHONE("Microphone", "microphone", listOf("android.permission.RECORD_AUDIO")),
    PHOTOS("Photos", "photos", listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO")),
    LOCATION("Location", "location", listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")),
    CONTACTS("Contacts", "contacts", listOf("android.permission.READ_CONTACTS")),
    CALENDAR("Calendar", "calendar", listOf("android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR")),
    NOTIFICATIONS("Notifications", null, listOf("android.permission.POST_NOTIFICATIONS")),
    MOTION("Motion", "motion", emptyList()),
    REMINDERS("Reminders", "reminders", emptyList()),
}

enum class PermissionAction { GRANT, REVOKE, RESET }

/** A place the device's location can be set to in one click (the popup's presets, shared with the editors). */
data class LocationPreset(val name: String, val latitude: Double, val longitude: Double)


/** Changes simulator and emulator settings through `simctl` and `adb`. */
class DeviceSettingsService(private val ctx: DocksideContext) {
    private val scope: kotlinx.coroutines.CoroutineScope get() = ctx.scope

    /** Keeps re-sending the emulated position to an Android device (see setLocation). */
    private var androidLocationJob: kotlinx.coroutines.Job? = null

    private fun device(): DeviceDescriptor =
        DeviceManager.getInstance(ctx).selected.value?.takeIf { it.running } ?: error("No running device is selected.")

    private fun adb(device: DeviceDescriptor): Adb =
        DeviceManager.getInstance(ctx).android.adbFor(device) ?: error("${device.name} is not reachable over adb.")

    private fun appId(device: DeviceDescriptor): String =
        AppRunner.getInstance(ctx).identity?.idFor(device.platform) ?: error("Run the app first so its identifier is known.")

    private suspend fun simctl(vararg args: String) {
        Cli.runOrThrow("xcrun", "simctl", *args)
    }

    private suspend fun shell(device: DeviceDescriptor, vararg args: String) {
        val result = adb(device).shell(*args)
        if (!result.ok || result.stdout.contains("Exception") || result.stdout.startsWith("Error")) {
            error(result.stdout.ifBlank { result.stderr }.trim().take(300))
        }
    }

    /** The display settings the accessibility checks change, to put back afterwards. */
    /**
     * [animationScales]: Android's animator, transition and window animation scales ("null" when
     * unset); [reduceMotion]: iOS's Reduce Motion.
     */
    data class DisplaySnapshot(
        val platform: DevicePlatform,
        val textSize: String,
        val dark: Boolean,
        val increaseContrast: Boolean?,
        val reduceMotion: Boolean? = null,
        val animationScales: List<String> = emptyList(),
        /** Android's display size: the density override (`wm density`), null when none is set. */
        val densityOverride: Int? = null,
    )

    suspend fun displaySnapshot(): DisplaySnapshot {
        val d = device()
        return when (d.platform) {
            DevicePlatform.IOS -> {
                suspend fun ui(what: String) = Cli.run("xcrun", "simctl", "ui", d.id, what).stdout.trim()
                val reduceMotion = Cli.run("xcrun", "simctl", "spawn", d.id, "defaults", "read", "com.apple.Accessibility", "ReduceMotionEnabled").stdout.trim() == "1"
                DisplaySnapshot(d.platform, ui("content_size"), ui("appearance") == "dark", ui("increase_contrast") == "enabled", reduceMotion)
            }
            DevicePlatform.ANDROID -> {
                val adb = adb(d)
                DisplaySnapshot(
                    d.platform,
                    adb.shell("settings", "get", "system", "font_scale").stdout.trim().takeIf { it.toDoubleOrNull() != null } ?: "1.0",
                    adb.shell("cmd", "uimode", "night").stdout.contains("yes"),
                    null,
                    animationScales = ANIMATION_SCALES.map { adb.shell("settings", "get", "global", it).stdout.trim().ifEmpty { "null" } },
                    densityOverride = density(adb.shell("wm", "density").stdout).second,
                )
            }
        }
    }

    suspend fun restoreDisplay(snapshot: DisplaySnapshot) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> {
                simctl("ui", d.id, "content_size", snapshot.textSize)
                simctl("ui", d.id, "appearance", if (snapshot.dark) "dark" else "light")
                snapshot.increaseContrast?.let { simctl("ui", d.id, "increase_contrast", if (it) "enabled" else "disabled") }
                snapshot.reduceMotion?.let { setReduceMotion(it) }
            }
            DevicePlatform.ANDROID -> {
                shell(d, "settings", "put", "system", "font_scale", snapshot.textSize)
                shell(d, "cmd", "uimode", "night", if (snapshot.dark) "yes" else "no")
                ANIMATION_SCALES.zip(snapshot.animationScales).forEach { (key, value) ->
                    if (value == "null") shell(d, "settings", "delete", "global", key) else shell(d, "settings", "put", "global", key, value)
                }
                // Changing the density recreates the app's activity: only when it differs.
                val current = density(adb(d).shell("wm", "density").stdout).second
                if (current != snapshot.densityOverride) {
                    if (snapshot.densityOverride == null) shell(d, "wm", "density", "reset") else shell(d, "wm", "density", snapshot.densityOverride.toString())
                }
            }
        }
    }

    /**
     * Reduce Motion. iOS: the accessibility preference, then the notification apps listen for
     * (AccessibilityInfo's reduceMotionChanged). Android has no such switch: apps (React Native's
     * isReduceMotionEnabled, Reanimated) read "Remove animations", that is animation scales of 0.
     */
    suspend fun setReduceMotion(on: Boolean) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> {
                simctl("spawn", d.id, "defaults", "write", "com.apple.Accessibility", "ReduceMotionEnabled", "-bool", on.toString())
                simctl("spawn", d.id, "notifyutil", "-p", "com.apple.accessibility.reduce.motion.status")
            }
            DevicePlatform.ANDROID -> ANIMATION_SCALES.forEach { shell(d, "settings", "put", "global", it, if (on) "0" else "1") }
        }
    }

    /**
     * Android's native animation durations (screen transitions, Animated's native driver, the
     * system's own animations): 10 makes them ten times slower, 1 is normal. False on iOS.
     */
    suspend fun setAnimationScale(scale: Double): Boolean {
        val d = device()
        if (d.platform != DevicePlatform.ANDROID) return false
        val text = if (scale == Math.floor(scale)) scale.toInt().toString() else scale.toString()
        ANIMATION_SCALES.forEach { shell(d, "settings", "put", "global", it, text) }
        return true
    }

    /**
     * Android's largest display size, as Settings › Display size offers it (AOSP DisplayDensityUtils):
     * 1.5× the physical density, at most what keeps the screen 320 dp wide. False on iOS: the
     * simulator's Display Zoom cannot be changed while it runs.
     */
    suspend fun setLargestDisplaySize(): Boolean {
        val d = device()
        if (d.platform != DevicePlatform.ANDROID) return false
        val adb = adb(d)
        val physical = density(adb.shell("wm", "density").stdout).first ?: return false
        val size = Regex("""Physical size: (\d+)x(\d+)""").find(adb.shell("wm", "size").stdout) ?: return false
        val minSide = minOf(size.groupValues[1].toInt(), size.groupValues[2].toInt())
        val largest = minOf((physical * 1.5).toInt(), 160 * minSide / 320)
        if (largest <= physical) return false
        shell(d, "wm", "density", largest.toString())
        return true
    }

    /** `wm density` output: the physical density and the override (null when none). */
    private fun density(output: String): Pair<Int?, Int?> =
        Regex("""Physical density: (\d+)""").find(output)?.groupValues?.get(1)?.toInt() to
            Regex("""Override density: (\d+)""").find(output)?.groupValues?.get(1)?.toInt()

    /** The largest text size the system offers (iOS accessibility sizes, Android 200%). */
    suspend fun setLargestTextSize() {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> simctl("ui", d.id, "content_size", "accessibility-extra-extra-extra-large")
            DevicePlatform.ANDROID -> shell(d, "settings", "put", "system", "font_scale", "2.0")
        }
    }

    suspend fun setAppearance(appearance: Appearance) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> simctl("ui", d.id, "appearance", appearance.name.lowercase())
            DevicePlatform.ANDROID -> shell(d, "cmd", "uimode", "night", if (appearance == Appearance.DARK) "yes" else "no")
        }
    }

    suspend fun setTextSize(size: TextSize) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> simctl("ui", d.id, "content_size", size.iosCategory)
            DevicePlatform.ANDROID -> shell(d, "settings", "put", "system", "font_scale", size.androidScale)
        }
    }

    suspend fun setIncreaseContrast(on: Boolean) {
        val d = device()
        if (d.platform != DevicePlatform.IOS) error("Increase contrast is an iOS setting.")
        simctl("ui", d.id, "increase_contrast", if (on) "enabled" else "disabled")
    }

    /** Sets the app's language (e.g. `fr-FR`); the app restarts to apply it. */
    /** The app's own language (null: it follows the system's). */
    suspend fun appLocale(): String? {
        val d = device()
        val app = appId(d)
        return when (d.platform) {
            DevicePlatform.IOS -> dev.dockside.device.ios.Simctl.readAppDefault(d.id, app, "AppleLocale")?.replace('_', '-')?.ifEmpty { null }
            DevicePlatform.ANDROID -> Regex("""Locales for .*? are:? \[?([^\]\s]*)""").find(adb(d).shell("cmd", "locale", "get-app-locales", app).stdout)?.groupValues?.get(1)?.ifEmpty { null }
        }
    }

    /** The app follows the system's language again. */
    suspend fun resetLocale() {
        val d = device()
        val app = appId(d)
        when (d.platform) {
            DevicePlatform.IOS -> {
                dev.dockside.device.ios.Simctl.deleteAppDefault(d.id, app, "AppleLanguages")
                dev.dockside.device.ios.Simctl.deleteAppDefault(d.id, app, "AppleLocale")
                // The app reads its language when it starts: quit it and start it again.
                if (!AppRunner.getInstance(ctx).relaunch()) AppRunner.getInstance(ctx).run()
            }
            DevicePlatform.ANDROID -> {
                adb(d).shell("cmd", "locale", "set-app-locales", app, "--locales", "\"\"")
                if (!AppRunner.getInstance(ctx).relaunch()) AppRunner.getInstance(ctx).run()
            }
        }
    }

    suspend fun setLocale(locale: String) {
        val d = device()
        val app = appId(d)
        when (d.platform) {
            DevicePlatform.IOS -> {
                val language = locale.substringBefore('-')
                dev.dockside.device.ios.Simctl.writeAppDefault(d.id, app, "AppleLanguages", "-array", locale, language)
                dev.dockside.device.ios.Simctl.writeAppDefault(d.id, app, "AppleLocale", "-string", locale.replace('-', '_'))
                // The app reads its language when it starts: quit it and start it again.
                if (!AppRunner.getInstance(ctx).relaunch()) AppRunner.getInstance(ctx).run()
            }
            DevicePlatform.ANDROID -> {
                shell(d, "cmd", "locale", "set-app-locales", app, "--locales", locale)
                // The JS side reads the language when it starts.
                if (!AppRunner.getInstance(ctx).relaunch()) AppRunner.getInstance(ctx).run()
            }
        }
    }

    suspend fun setLocation(latitude: Double, longitude: Double) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> simctl("location", d.id, "set", "$latitude,$longitude")
            DevicePlatform.ANDROID -> {
                // Android's mock-location mechanism: a test GPS provider whose position the system
                // (and Play Services' fused provider) reports to apps. Recent emulators no longer pass
                // console or gRPC GPS fixes on to the system, so this is what apps reliably see.
                val adb = adb(d)
                adb.shell("appops", "set", "--uid", "2000", "MOCK_LOCATION", "allow")
                adb.shell("cmd", "location", "providers", "add-test-provider", "gps", "--supportsAltitude", "--supportsSpeed", "--supportsBearing")
                adb.shell("cmd", "location", "providers", "set-test-provider-enabled", "gps", "true")
                suspend fun push() = adb.shell("cmd", "location", "providers", "set-test-provider-location", "gps", "--location", "$latitude,$longitude", "--accuracy", "3")
                val set = push()
                if ("Exception" in set.stdout || "Exception" in set.stderr) error((set.stdout + set.stderr).lineSequence().take(2).joinToString(" "))
                // Like a real GPS, keep reporting the position: apps asking for a fresh fix
                // (getCurrentPosition, watchPosition) only get positions sent after they asked.
                androidLocationJob?.cancel()
                androidLocationJob = scope.launch {
                    while (DeviceManager.getInstance(ctx).selected.value?.id == d.id) {
                        kotlinx.coroutines.delay(2000)
                        runCatching { push() }
                    }
                }
                // Also move the emulator's own GPS, for tools that read it.
                val session = DeviceManager.getInstance(ctx).session.value as? dev.dockside.device.android.EmulatorGrpcSession
                if (session != null && session.device.id == d.id) runCatching { session.setGps(latitude, longitude) }
            }
        }
    }

    /** A clean, fixed status bar for screenshots (9:41, full battery and signal). */
    suspend fun setCleanStatusBar(on: Boolean) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> if (on) {
                simctl(
                    "status_bar", d.id, "override", "--time", "9:41", "--dataNetwork", "wifi", "--wifiMode", "active",
                    "--wifiBars", "3", "--cellularMode", "active", "--cellularBars", "4", "--batteryState", "charged", "--batteryLevel", "100",
                )
            } else {
                simctl("status_bar", d.id, "clear")
            }
            DevicePlatform.ANDROID -> {
                val adb = adb(d)
                if (on) {
                    adb.shell("settings", "put", "global", "sysui_demo_allowed", "1")
                    fun demo(vararg extras: String) = listOf("am", "broadcast", "-a", "com.android.systemui.demo") + extras
                    for (command in listOf(
                        demo("-e", "command", "enter"),
                        demo("-e", "command", "clock", "-e", "hhmm", "0941"),
                        demo("-e", "command", "battery", "-e", "level", "100", "-e", "plugged", "false"),
                        demo("-e", "command", "network", "-e", "wifi", "show", "-e", "level", "4"),
                        demo("-e", "command", "notifications", "-e", "visible", "false"),
                    )) adb.shell(*command.toTypedArray())
                } else {
                    adb.shell("am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "exit")
                }
            }
        }
    }

    suspend fun setPermission(permission: AppPermission, action: PermissionAction) {
        val d = device()
        val app = appId(d)
        when (d.platform) {
            DevicePlatform.IOS -> when {
                permission == AppPermission.NOTIFICATIONS -> setIosNotifications(d, app, action)
                else -> {
                    val service = permission.iosService ?: error("${permission.label} cannot be set on iOS.")
                    simctl("privacy", d.id, action.name.lowercase(), service, app)
                }
            }
            DevicePlatform.ANDROID -> permission.androidPermissions.forEach { name ->
                // Some permissions do not exist on every API level; ignore those.
                val adb = adb(d)
                when (action) {
                    PermissionAction.GRANT -> adb.shell("pm", "grant", app, name)
                    PermissionAction.REVOKE -> {
                        adb.shell("pm", "revoke", app, name)
                        // Like a user's "Don't allow": the app is not asked again.
                        adb.shell("pm", "set-permission-flags", app, name, "user-set")
                    }
                    PermissionAction.RESET -> {
                        // Back to "ask": revoked and no user decision recorded.
                        adb.shell("pm", "revoke", app, name)
                        adb.shell("pm", "clear-permission-flags", app, name, "user-set", "user-fixed")
                    }
                }
            }
        }
    }

    /**
     * iOS keeps notification authorization in BulletinBoard's settings store rather than TCC, and
     * SpringBoard only reads it when it starts (restarting SpringBoard alone makes it crash on the
     * simulator). So the simulator is shut down, the helper writes the app's entry, and the
     * simulator boots again; the app is relaunched if it was running, as iOS ends it anyway.
     */
    private suspend fun setIosNotifications(d: DeviceDescriptor, app: String, action: PermissionAction) {
        val helper = dev.dockside.device.ios.SimHelper.locate() ?: error("The simulator helper is missing from the plugin.")
        val home = Cli.runOrThrow("xcrun", "simctl", "getenv", d.id, "HOME").stdout.trim()
        val verb = when (action) {
            PermissionAction.GRANT -> "grant"
            PermissionAction.REVOKE -> "deny"
            PermissionAction.RESET -> "reset"
        }
        val wasRunning = Cli.run("xcrun", "simctl", "spawn", d.id, "launchctl", "list").stdout.lines().any { "UIKitApplication:$app[" in it }
        DeviceManager.getInstance(ctx).restartSelected("to apply the notification permission") {
            Cli.runOrThrow(helper.path, "--notification-permission", verb, "--data-dir", home, "--bundle-id", app)
        }
        Cli.run(listOf("xcrun", "simctl", "bootstatus", d.id, "-b"), timeout = kotlin.time.Duration.parse("3m"))
        if (wasRunning) AppRunner.getInstance(ctx).run()
    }

    /** Simulates a matching (or failing) Face ID / fingerprint scan. */
    suspend fun biometricScan(match: Boolean) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> {
                val name = if (match) "com.apple.BiometricKit_Sim.pearl.match" else "com.apple.BiometricKit_Sim.pearl.nomatch"
                Cli.runOrThrow("xcrun", "simctl", "spawn", d.id, "notifyutil", "-p", name)
            }
            DevicePlatform.ANDROID -> {
                val result = adb(d).run("emu", "finger", "touch", if (match) "1" else "9")
                if (!result.ok) error(result.stderr.ifBlank { result.stdout })
            }
        }
    }

    /** Enrolls (or removes) Face ID on the simulator. */
    suspend fun setBiometricEnrolled(enrolled: Boolean) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> {
                Cli.runOrThrow("xcrun", "simctl", "spawn", d.id, "notifyutil", "-s", "com.apple.BiometricKit.enrollmentChanged", if (enrolled) "1" else "0")
                Cli.runOrThrow("xcrun", "simctl", "spawn", d.id, "notifyutil", "-p", "com.apple.BiometricKit.enrollmentChanged")
            }
            DevicePlatform.ANDROID -> {
                val adb = adb(d)
                if (enrolled) {
                    AndroidFingerprint.enroll(adb)
                    // Enrollment opened Settings: bring the app back.
                    AppRunner.getInstance(ctx).identity?.idFor(d.platform)?.let { app ->
                        if (adb.isInstalled(app)) adb.shell("monkey", "-p", app, "-c", "android.intent.category.LAUNCHER", "1")
                    }
                } else {
                    AndroidFingerprint.unenroll(adb)
                }
            }
        }
    }

    /** Puts files of this Mac among the device's photos and files (see [SendFiles]). Answers with where they went. */
    suspend fun sendFiles(files: List<java.io.File>): String = dev.dockside.device.SendFiles.send(ctx, device(), files)

    /** Copies text into the device's clipboard, or types it where that is out of reach. */
    suspend fun pasteToDevice(text: String) {
        if (!setClipboard(text)) DeviceManager.getInstance(ctx).input { it.key(KeyInput.Text(text)) }
    }

    /** False when this device has no way to set it. */
    private suspend fun setClipboard(text: String, d: DeviceDescriptor = device()): Boolean {
        when (d.platform) {
            DevicePlatform.IOS -> {
                if (dev.dockside.device.ios.Devicectl.isPhysical(d)) throw IllegalStateException("Apple's tools can't write the clipboard of a physical iPhone; they write a simulator's.")
                dev.dockside.device.ios.SimClipboard.write(d.id, text)
            }
            DevicePlatform.ANDROID -> {
                // An emulator takes it through its control API.
                emulatorOf(d)?.let { if (runCatching { it.setClipboard(text) }.isSuccess) return true }
                // Not available on every image.
                val result = adb(d).shell("cmd", "clipboard", "set-text", text)
                if (!result.ok || result.stdout.contains("Unknown") || result.stderr.isNotBlank()) return false
            }
        }
        return true
    }

    /** The text on the device's clipboard (empty when it holds none): from a simulator or an Android emulator. */
    suspend fun readClipboard(): String = readClipboard(device())

    private suspend fun readClipboard(d: DeviceDescriptor): String {
        return when (d.platform) {
            DevicePlatform.IOS -> {
                if (dev.dockside.device.ios.Devicectl.isPhysical(d)) throw IllegalStateException("Apple's tools can't read the clipboard of a physical iPhone; they read a simulator's.")
                val result = Cli.run("xcrun", "simctl", "pbpaste", d.id)
                result.orThrow(listOf("simctl", "pbpaste"))
                result.stdout
            }
            DevicePlatform.ANDROID -> emulatorOf(d)?.getClipboard()
                ?: throw IllegalStateException("Dockside reads the clipboard of an Android emulator, through its control API; ${d.name} has none.")
        }
    }

    /** The clipboard of the Mac, which the host of this service reaches. */
    interface HostClipboard {
        suspend fun read(): String
        suspend fun write(text: String)
    }

    /** What a clipboard shortcut did. [copied]: how many characters are now on the host's clipboard. */
    class Edited(val copied: Int? = null, val problem: String? = null)

    /**
     * The device view's ⌘A, ⌘C, ⌘X and ⌘V: the shortcut in the app, with the [host]'s clipboard. All of it is one step of
     * the device's input: keys typed before it come before it, keys typed after it wait, and ⌘V right after ⌘C pastes what
     * was copied. Answers with the problem rather than throwing it.
     */
    suspend fun edit(key: EditKey, host: HostClipboard): Edited {
        val manager = DeviceManager.getInstance(ctx)
        val shown = manager.session.value ?: return Edited(problem = "No device is running.")
        val done = CompletableDeferred<Edited>()
        manager.input(mirror = false) { session ->
            // Nobody waits any more: it must not change the field later.
            if (!done.isActive) return@input
            // Another device was selected while it waited: it is not given what was meant for the first.
            if (session !== shown) {
                done.complete(Edited(problem = "${shown.device.name} is not shown any more."))
                return@input
            }
            // A phone that only shows its screen must not be given the host's clipboard either.
            if (!session.capabilities.interactive) {
                done.complete(Edited(problem = "${session.device.name} does not take input from Dockside now."))
                return@input
            }
            // A job of its own: it ends with its caller, and whatever ends it, the device's input goes on.
            supervisorScope {
                val step = async { press(session, key, host) }
                done.invokeOnCompletion { step.cancel() }
                try {
                    done.complete(step.await())
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    done.complete(Edited(problem = NO_ANSWER))
                } catch (e: Exception) {
                    done.complete(Edited(problem = e.message ?: e.toString()))
                }
            }
        }
        try {
            return withTimeoutOrNull(EDIT_TIMEOUT) { done.await() } ?: Edited(problem = NO_ANSWER)
        } finally {
            done.cancel()
        }
    }

    /** The app and the clipboards are those of the device selected now, which must still be the one the key was pressed on. */
    private fun checkShown(session: DeviceSession) =
        check(DeviceManager.getInstance(ctx).session.value === session) { "${session.device.name} is not shown any more." }

    private suspend fun press(session: DeviceSession, key: EditKey, host: HostClipboard): Edited {
        when (key) {
            EditKey.SELECT_ALL -> session.edit(key)
            EditKey.PASTE -> return paste(session, host.read().ifEmpty { return Edited(problem = "The clipboard holds no text.") })
            EditKey.COPY, EditKey.CUT -> return copy(session, key, host)
        }
        return Edited()
    }

    private suspend fun paste(session: DeviceSession, text: String): Edited {
        checkShown(session)
        val ios = session.device.platform == DevicePlatform.IOS
        val own = ios && appCopies(text)
        // The clipboard of an Android phone, and of a few emulators, is out of reach: the text is typed.
        val reached = own || (ios || emulatorOf(session.device) != null) && setClipboard(text, session.device)
        val pasted = reached && try {
            session.edit(EditKey.PASTE)
            true
        } catch (e: UnsupportedOperationException) {
            // An emulator that adb does not reach has no shortcuts, but takes text. A simulator without the one takes neither.
            if (ios) throw e
            false
        }
        if (!pasted) session.key(KeyInput.Text(text))
        if (ios) delay(PASTE_WAIT)
        dev.dockside.testing.FlowRecorder.getInstance(ctx).onKey(KeyInput.Text(text))
        note("Pasted ${text.length} characters")
        return Edited(problem = PASTE_BY_HAND.takeIf { ios && !own })
    }

    /** A cut is a copy first: nothing is deleted before its text is on the host's clipboard. */
    private suspend fun copy(session: DeviceSession, key: EditKey, host: HostClipboard): Edited {
        val text = selected({ readClipboard(session.device) }, { setClipboard(it, session.device) }) { session.edit(EditKey.COPY) }
            ?: return Edited(problem = "No text is selected.")
        checkShown(session)
        host.write(text)
        if (key == EditKey.CUT) session.edit(key)
        note(if (key == EditKey.CUT) "Cut" else "Copied")
        return Edited(copied = text.length)
    }

    private fun note(what: String) = dev.dockside.timeline.TimelineService.getInstance(ctx).note(dev.dockside.timeline.Lane.INPUT, what)

    /**
     * iOS lets an app paste the text that it copied itself. For one from outside it wants a person's consent, and the
     * simulator refuses a key press without asking.
     */
    private suspend fun appCopies(text: String): Boolean = try {
        val answer = RuntimeBridge.getInstance(ctx).callAsync("copyText", buildJsonObject { put("text", text) }, timeoutMillis = 2_000)
        (answer as? JsonPrimitive)?.booleanOrNull == true
    } catch (e: CancellationException) {
        // Its own time limit ends in one too.
        currentCoroutineContext().ensureActive()
        false
    } catch (e: Exception) {
        docksideLog().info("The app did not copy the text itself", e)
        false
    }

    /** The emulator control session of [d], when it is an emulator shown now. */
    private fun emulatorOf(d: DeviceDescriptor): dev.dockside.device.android.EmulatorGrpcSession? =
        (DeviceManager.getInstance(ctx).session.value as? dev.dockside.device.android.EmulatorGrpcSession)?.takeIf { it.device.id == d.id }

    suspend fun openUrl(url: String) {
        val d = device()
        when (d.platform) {
            DevicePlatform.IOS -> if (dev.dockside.device.ios.Devicectl.isPhysical(d)) {
                // devicectl has no "open URL": the URL goes to the app that opens it, which keeps running.
                val identity = AppRunner.getInstance(ctx).identity
                val scheme = url.substringBefore("://", "").lowercase()
                val app = when {
                    scheme == "http" || scheme == "https" -> "com.apple.mobilesafari"
                    else -> identity?.iosBundleId ?: error("Run the app first: Dockside opens links on a physical device through the app.")
                }
                dev.dockside.device.ios.Devicectl.launch(d, app, url = url, terminateExisting = false)
            } else {
                warnAboutOtherApps(d, url)
                dev.dockside.device.ios.Simctl.openUrl(d.id, url)
            }
            DevicePlatform.ANDROID -> adb(d).openUrl(url, AppRunner.getInstance(ctx).identity?.androidPackage)
        }
    }

    private val warnedSchemes = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Tells once per simulator and scheme when another installed app also opens the link's scheme. */
    private suspend fun warnAboutOtherApps(d: dev.dockside.device.DeviceDescriptor, url: String) {
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme.isEmpty() || scheme == "http" || scheme == "https") return
        val ours = AppRunner.getInstance(ctx).identity?.iosBundleId ?: return
        if (!warnedSchemes.add("${d.id}:$scheme")) return
        val others = runCatching { dev.dockside.device.ios.Simctl.appsClaiming(d.id, scheme) }.getOrDefault(emptyList()).filter { it != ours }
        if (others.isEmpty()) return
        docksideLogger<DeviceSettingsService>().info("Other apps on ${d.id} open $scheme:// links: $others")
        ctx.notifier.notify(
            "Another app also opens $scheme:// links",
            "${others.joinToString()} on ${d.name} uses the same scheme, so iOS may open links in it instead of $ours. Uninstall it from the simulator.",
            NoticeLevel.WARNING,
            listOf(NoticeAction("Uninstall ${if (others.size == 1) others.single() else "them"}") {
                scope.launch { others.forEach { runCatching { dev.dockside.util.Cli.run("xcrun", "simctl", "uninstall", d.id, it) } } }
            }),
        )
    }

    companion object : ServiceKey<DeviceSettingsService>(::DeviceSettingsService) {
        val LOCATION_PRESETS = listOf(
            LocationPreset("Paris", 48.8566, 2.3522),
            LocationPreset("New York", 40.7128, -74.0060),
            LocationPreset("Tokyo", 35.6762, 139.6503),
            LocationPreset("San Francisco", 37.7749, -122.4194),
        )

        /** With what was typed before it, which may be a long text. */
        private val EDIT_TIMEOUT = 20.seconds

        /** iOS fetches the text after the shortcut: a key pressed at once would come before it. */
        private val PASTE_WAIT = 150.milliseconds

        /**
         * The text that [copy] puts on a clipboard, or null when it puts none there. A clipboard that stays the same may
         * have held that text already: [copy] is then done again over a text of our own, and one that nothing replaced
         * gives way to what was there.
         */
        internal suspend fun selected(read: suspend () -> String, write: suspend (String) -> Boolean, wait: Duration = COPY_WAIT, copy: suspend () -> Unit): String? {
            suspend fun copiedOver(old: String): String? {
                copy()
                return withTimeoutOrNull(wait) {
                    var now = read()
                    while (now == old || now.isEmpty()) {
                        delay(100)
                        now = read()
                    }
                    now
                }
            }
            val before = read()
            copiedOver(before)?.let { return it }
            if (before.isEmpty()) return null
            val own = "Dockside ${System.nanoTime()}"
            var text: String? = null
            try {
                if (write(own)) text = copiedOver(own)
            } finally {
                if (text == null) withContext(NonCancellable) { write(before) }
            }
            return text
        }

        private const val NO_ANSWER = "The device did not answer."
        private const val PASTE_BY_HAND = "The text is on the device's clipboard. If it did not appear, hold the field and choose Paste: iOS lets only your own app, connected to Dockside, paste from here."

        /** For an app to put what it copied on the clipboard. */
        private val COPY_WAIT = 1500.milliseconds

        private val ANIMATION_SCALES = listOf("animator_duration_scale", "transition_animation_scale", "window_animation_scale")
    }
}
