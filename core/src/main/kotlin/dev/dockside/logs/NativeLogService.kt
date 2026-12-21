package dev.dockside.logs

import dev.dockside.core.process.ManagedProcess
import dev.dockside.core.process.CommandLine
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.android.AndroidSdk
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.util.Cli
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Streams the app's native log (unified log on iOS, logcat on Android) after each launch. */
class NativeLogService(private val ctx: DocksideContext) : AutoCloseable {
    private val scope: CoroutineScope get() = ctx.scope

    private val _process = MutableStateFlow<ManagedProcess?>(null)
    val process: StateFlow<ManagedProcess?> = _process.asStateFlow()

    private var streamJob: kotlinx.coroutines.Job? = null

    /** Shown in the Native Logs tab when the log can't be streamed (a physical iPhone). */
    private val _note = MutableStateFlow<String?>(null)
    val note: StateFlow<String?> = _note.asStateFlow()

    /** The last lines of the native log, for agents (the tab shows the console itself). */
    private val recent = ArrayDeque<String>()
    private val partial = StringBuilder()

    /**
     * The number before the first line's. It is the time this service started, in milliseconds, so that a number
     * given before the IDE restarted is below every number given since (no app logs a line each millisecond for a
     * whole session), and is not taken for one of these lines.
     */
    internal val start = System.currentTimeMillis()

    /** The number of the newest line kept, or [start]. */
    private var kept = start

    fun recentLines(): List<String> = synchronized(recent) { recent.toList() }

    /**
     * Lines kept after line number [after] (0 for all), oldest first. A number that is not one of this service's
     * comes from before the IDE restarted: everything kept is returned.
     */
    fun linesAfter(after: Long): LinesAfter = synchronized(recent) {
        val restarted = after != 0L && after !in start..kept
        val from = if (restarted || after == 0L) start else after
        val first = kept - recent.size + 1
        val skip = (from + 1 - first).coerceIn(0, recent.size.toLong()).toInt()
        LinesAfter(recent.drop(skip), if (kept == start) 0 else kept, missed = (first - 1 - from).coerceAtLeast(0), restarted)
    }

    /**
     * [lines] after a cursor, the cursor for the next call ([last], 0 when no line was kept yet), how many lines between went before they
     * were read, and whether the cursor was from before the count started again.
     */
    class LinesAfter(val lines: List<String>, val last: Long, val missed: Long, val restarted: Boolean)

    internal fun keepForTest(text: String) = keep(text)

    private fun keep(text: String) = synchronized(recent) {
        partial.append(text)
        while (true) {
            val end = partial.indexOf("\n")
            if (end < 0) break
            recent.addLast(partial.substring(0, end).trimEnd('\r'))
            kept++
            partial.delete(0, end + 1)
            if (recent.size > MAX_LINES) recent.removeFirst()
        }
    }

    init {
        scope.launch {
            AppRunner.getInstance(ctx).state.collect { state ->
                if (state is RunState.Launched && state.appId != null) follow(state)
            }
        }
    }

    /**
     * Keeps a log stream for the launched app running: it is started again whenever it ends (a
     * simulator or emulator restart ends it), until another launch or another device takes over.
     */
    private fun follow(state: RunState.Launched) {
        streamJob?.cancel()
        stop()
        if (state.device.platform == DevicePlatform.IOS && isPhysical(state.device.id)) {
            // Apple's tools stream a simulator's log, not a device's.
            _note.value = "Native logs from a physical iPhone or iPad are not shown here yet: open Console.app, choose " +
                "${state.device.name} in its sidebar, press Start and search for ${state.appId}. The JavaScript logs are in the Logs tab."
            return
        }
        _note.value = null
        streamJob = scope.launch {
            while (true) {
                val selected = DeviceManager.getInstance(ctx).selected.value
                if (selected != null && selected.id != state.device.id) break
                val handler = start(state)
                if (handler != null) {
                    _process.value = handler
                    while (!handler.isTerminated) delay(1000)
                }
                delay(3000)
            }
        }
    }

    private suspend fun start(state: RunState.Launched): ManagedProcess? {
        val appId = state.appId ?: return null
        val device = state.device
        val line = when (device.platform) {
            DevicePlatform.IOS -> {
                // Waits for the simulator to be booted again after a restart.
                if (device.id !in Cli.run("xcrun", "simctl", "list", "devices", "booted").stdout) return null
                val executable = iosExecutable(device.id, appId) ?: return null
                CommandLine(
                    "xcrun", "simctl", "spawn", device.id, "log", "stream", "--style", "compact", "--level", "info",
                    "--predicate", "process == \"$executable\"",
                )
            }
            DevicePlatform.ANDROID -> {
                val adb = DeviceManager.getInstance(ctx).android.adbFor(device) ?: return null
                val sdk = AndroidSdk.locate() ?: return null
                // Follow the app's uid rather than one pid, so restarts of the app stay in the log.
                val uid = Regex("""package:${Regex.escape(appId)} uid:(\d+)""").find(adb.shell("pm", "list", "packages", "-U", appId).stdout)?.groupValues?.get(1)
                val filter = if (uid != null) listOf("--uid=$uid") else {
                    val pid = adb.pidOf(appId) ?: return null
                    listOf("--pid", pid.toString())
                }
                CommandLine(listOf(sdk.adb.path, "-s", adb.serial, "logcat", "-v", "time", "-T", "1") + filter)
                    .withEnv(dev.dockside.device.android.Adb.ENV)
            }
        }
        val process = line.process()
        process.addListener(object : ManagedProcess.Listener {
            override fun onOutput(stream: ManagedProcess.Stream, text: String) {
                if (stream != ManagedProcess.Stream.SYSTEM) keep(text)
            }
        })
        return runCatching { process.start() }
            .onFailure { docksideLog().info("Could not stream native logs", it) }.getOrNull()
    }

    private suspend fun iosExecutable(udid: String, bundleId: String): String? {
        val container = Cli.run("xcrun", "simctl", "get_app_container", udid, bundleId).stdout.trim()
        if (container.isEmpty()) return null
        val plist = "$container/Info.plist"
        return Cli.run("/usr/libexec/PlistBuddy", "-c", "Print :CFBundleExecutable", plist).stdout.trim().ifEmpty { null }
    }

    private fun isPhysical(id: String) = id.startsWith(dev.dockside.device.ios.Devicectl.PREFIX)

    fun stop() {
        _process.value?.stop()
    }

    override fun close() {
        streamJob?.cancel()
        stop()
    }

    companion object : ServiceKey<NativeLogService>(::NativeLogService) {
        internal const val MAX_LINES = 5000
    }
}
