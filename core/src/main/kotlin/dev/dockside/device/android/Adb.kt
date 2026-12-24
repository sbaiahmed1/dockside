package dev.dockside.device.android

import dev.dockside.util.Cli
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** `adb -s <serial> ...` helpers. */
class Adb(private val sdk: AndroidSdk, val serial: String) {
    private fun cmd(vararg args: String) = listOf(sdk.adb.path, "-s", serial) + args

    /** The command line for `adb -s <serial> <args>`, for processes Dockside keeps running (run them with [ENV]). */
    fun command(vararg args: String): List<String> = cmd(*args)

    /** The Android API level (34 for Android 14), or null. */
    suspend fun sdkLevel(): Int? = shell("getprop", "ro.build.version.sdk", timeout = 10.seconds).stdout.trim().toIntOrNull()

    suspend fun run(vararg args: String, timeout: Duration = 60.seconds): Cli.Result {
        var result = Cli.run(cmd(*args), timeout, env = ENV)
        var attempt = 1
        while (!result.ok && isTransient(result) && attempt < 3) {
            // The adb server restarted or the device briefly went offline: wait for it, then retry.
            Cli.run(cmd("wait-for-device"), 30.seconds, env = ENV)
            result = Cli.run(cmd(*args), timeout, env = ENV)
            attempt++
        }
        return result
    }

    private fun isTransient(result: Cli.Result): Boolean {
        val text = result.stderr + result.stdout
        return TRANSIENT_ERRORS.any { it in text } || "device '$serial' not found" in text
    }

    suspend fun shell(vararg args: String, timeout: Duration = 60.seconds): Cli.Result = run("shell", *args, timeout = timeout)

    /**
     * The name Expo CLI knows this device by (`expo run:android --device <name>`; Expo 57 and older
     * match names only, not serials): an emulator's AVD name, a phone's model as `adb devices -l`
     * writes it (spaces as underscores). Null when it cannot be read.
     */
    suspend fun expoDeviceName(): String? = if (serial.startsWith("emulator-")) {
        run("emu", "avd", "name").takeIf { it.ok }?.stdout?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() && it != "OK" }
    } else {
        shell("getprop", "ro.product.model").takeIf { it.ok }?.stdout?.trim()?.takeIf { it.isNotEmpty() }?.replace(' ', '_')
    }

    /** The screen as PNG bytes (`exec-out screencap -p`), or null. */
    suspend fun screencap(): ByteArray? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder(cmd("exec-out", "screencap", "-p")).also { it.environment().putAll(ENV) }.start()
            val bytes = process.inputStream.readAllBytes()
            process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            bytes.takeIf { it.size > 8 && it[1] == 'P'.code.toByte() }
        }.getOrNull()
    }

    suspend fun isBootCompleted(): Boolean = shell("getprop", "sys.boot_completed", timeout = 10.seconds).stdout.trim() == "1"

    /** Physical display size in pixels, e.g. from `Physical size: 1080x2400`. */
    suspend fun displaySize(): Pair<Int, Int>? = parseWmSize(shell("wm", "size").stdout)

    suspend fun install(apk: String) {
        run("install", "-r", "-t", apk, timeout = 5.minutes).orThrow(cmd("install", apk))
    }

    /** Makes `localhost:<devicePort>` on the device reach `<hostPort>` on this machine. */
    suspend fun reverse(devicePort: Int, hostPort: Int = devicePort) {
        run("reverse", "tcp:$devicePort", "tcp:$hostPort").orThrow(cmd("reverse", "tcp:$devicePort", "tcp:$hostPort"))
    }

    /** Undoes [reverse] for that device port (nothing happens when there is none). */
    suspend fun removeReverse(devicePort: Int) {
        run("reverse", "--remove", "tcp:$devicePort")
    }

    /** Starts the app, with the [extras] that `am start` takes. */
    suspend fun launch(packageName: String, extras: List<String> = emptyList()) {
        shell("am", "force-stop", packageName)
        if (extras.isNotEmpty()) {
            val activity = shell("cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", packageName)
                .stdout.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("$packageName/") } ?: throw IllegalStateException("$packageName has no activity to start.")
            // A nested class has a `$` in its name.
            val started = shell("am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", *extras.toTypedArray(), "-n", AdbShell.quote(activity))
            // `am` says so in its output, and older ones do not fail.
            if (!started.ok || Regex("(?m)^Error").containsMatchIn(started.stdout + "\n" + started.stderr)) throw IllegalStateException("Could not start $packageName: ${(started.stderr + started.stdout).trim()}")
            return
        }
        shell("monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1").orThrow(cmd("monkey", packageName))
    }

    suspend fun openUrl(url: String, packageName: String? = null, extras: List<String> = emptyList()) {
        // `adb shell` hands its arguments to the device's shell as one line: unquoted, a `&` in the link ends the command.
        val args = mutableListOf("am", "start", "-a", "android.intent.action.VIEW", "-d", AdbShell.quote(url))
        args += extras
        if (packageName != null) args += packageName
        shell(*args.toTypedArray()).orThrow(cmd(*args.toTypedArray()))
    }

    /**
     * Points a debug build at the bundler on [hostPort] (e.g. `localhost:8095`) through React
     * Native's `debug_http_host` preference, the setting its dev menu's "Change bundle location"
     * writes. On an emulator the default host is the computer's `10.0.2.2:<built-in port>`, which
     * adb's port forwarding cannot redirect. Other preferences in the file are kept. Returns false
     * when the app's files cannot be written (a release build).
     */
    suspend fun setDebugHttpHost(packageName: String, hostPort: String): Boolean {
        val file = "shared_prefs/${packageName}_preferences.xml"
        val existing = shell("run-as", packageName, "cat", file)
        if (existing.stderr.contains("not debuggable") || existing.stdout.contains("not debuggable")) return false
        val updated = withDebugHttpHost(existing.stdout.takeIf { existing.ok && "<map" in it }, hostPort)
        val write = Cli.run(
            cmd("shell", "run-as $packageName sh -c 'mkdir -p shared_prefs && cat > $file'"),
            env = ENV, stdin = updated.toByteArray(),
        )
        return write.ok
    }

    suspend fun pidOf(packageName: String): Int? = shell("pidof", "-s", packageName).stdout.trim().toIntOrNull()

    suspend fun isInstalled(packageName: String): Boolean =
        shell("pm", "path", packageName).stdout.contains("package:")

    companion object {
        /** The app's preferences XML with `debug_http_host` set to [hostPort] (created when [xml] is null). */
        fun withDebugHttpHost(xml: String?, hostPort: String): String {
            val entry = """    <string name="debug_http_host">$hostPort</string>"""
            return when {
                xml == null -> "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n$entry\n</map>\n"
                "name=\"debug_http_host\"" in xml -> xml.replace(Regex("""\n?\s*<string name="debug_http_host">[^<]*</string>"""), "\n$entry")
                "<map />" in xml -> xml.replace("<map />", "<map>\n$entry\n</map>")
                else -> xml.replace("</map>", "$entry\n</map>")
            }
        }

        /**
         * Environment for every adb process Dockside starts (and the tools it runs that start adb).
         * adb's mDNS discovery aborts the whole server when the network advertises a service name
         * it cannot parse (seen with adb 37.0.1); Dockside does not need mDNS, so it is turned off.
         * The setting applies to the adb server started by these processes.
         */
        val ENV: Map<String, String> = mapOf("ADB_MDNS" to "0")

        private val TRANSIENT_ERRORS = listOf(
            "device offline", "daemon not running", "cannot connect to daemon", "protocol fault",
            "Connection reset", "no devices/emulators found",
        )

        fun parseWmSize(text: String): Pair<Int, Int>? {
            // Prefer the override size when present: it is what is rendered.
            val lines = text.lines()
            val line = lines.firstOrNull { it.startsWith("Override size:") } ?: lines.firstOrNull { it.startsWith("Physical size:") }
            val match = line?.let { Regex("""(\d+)x(\d+)""").find(it) } ?: return null
            return match.groupValues[1].toInt() to match.groupValues[2].toInt()
        }
    }
}
