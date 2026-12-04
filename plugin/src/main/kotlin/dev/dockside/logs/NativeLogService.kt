package dev.dockside.logs

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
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
@Service(Service.Level.PROJECT)
class NativeLogService(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val _process = MutableStateFlow<ProcessHandler?>(null)
    val process: StateFlow<ProcessHandler?> = _process.asStateFlow()

    private var streamJob: kotlinx.coroutines.Job? = null

    /** Shown in the Native Logs tab when the log can't be streamed (a physical iPhone). */
    private val _note = MutableStateFlow<String?>(null)
    val note: StateFlow<String?> = _note.asStateFlow()

    /** The last lines of the native log, for agents (the tab shows the console itself). */
    private val recent = ArrayDeque<String>()
    private val partial = StringBuilder()

    fun recentLines(): List<String> = synchronized(recent) { recent.toList() }

    private fun keep(text: String) = synchronized(recent) {
        partial.append(text)
        while (true) {
            val end = partial.indexOf("\n")
            if (end < 0) break
            recent.addLast(partial.substring(0, end).trimEnd('\r'))
            partial.delete(0, end + 1)
            if (recent.size > MAX_LINES) recent.removeFirst()
        }
    }

    init {
        scope.launch {
            AppRunner.getInstance(project).state.collect { state ->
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
                val selected = DeviceManager.getInstance(project).selected.value
                if (selected != null && selected.id != state.device.id) break
                val handler = start(state)
                if (handler != null) {
                    handler.addProcessListener(object : com.intellij.execution.process.ProcessListener {
                        override fun onTextAvailable(event: com.intellij.execution.process.ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) {
                            if (outputType != com.intellij.execution.process.ProcessOutputTypes.SYSTEM) keep(event.text)
                        }
                    })
                    _process.value = handler
                    handler.startNotify()
                    while (!handler.isProcessTerminated) delay(1000)
                }
                delay(3000)
            }
        }
    }

    private suspend fun start(state: RunState.Launched): ProcessHandler? {
        val appId = state.appId ?: return null
        val device = state.device
        val line = when (device.platform) {
            DevicePlatform.IOS -> {
                // Waits for the simulator to be booted again after a restart.
                if (device.id !in Cli.run("xcrun", "simctl", "list", "devices", "booted").stdout) return null
                val executable = iosExecutable(device.id, appId) ?: return null
                GeneralCommandLine(
                    "xcrun", "simctl", "spawn", device.id, "log", "stream", "--style", "compact", "--level", "info",
                    "--predicate", "process == \"$executable\"",
                )
            }
            DevicePlatform.ANDROID -> {
                val adb = DeviceManager.getInstance(project).android.adbFor(device) ?: return null
                val sdk = AndroidSdk.locate() ?: return null
                // Follow the app's uid rather than one pid, so restarts of the app stay in the log.
                val uid = Regex("""package:${Regex.escape(appId)} uid:(\d+)""").find(adb.shell("pm", "list", "packages", "-U", appId).stdout)?.groupValues?.get(1)
                val filter = if (uid != null) listOf("--uid=$uid") else {
                    val pid = adb.pidOf(appId) ?: return null
                    listOf("--pid", pid.toString())
                }
                GeneralCommandLine(listOf(sdk.adb.path, "-s", adb.serial, "logcat", "-v", "time", "-T", "1") + filter)
                    .withEnvironment(dev.dockside.device.android.Adb.ENV)
            }
        }
        return runCatching { KillableColoredProcessHandler(line) }
            .onFailure { thisLogger().info("Could not stream native logs", it) }.getOrNull()
    }

    private suspend fun iosExecutable(udid: String, bundleId: String): String? {
        val container = Cli.run("xcrun", "simctl", "get_app_container", udid, bundleId).stdout.trim()
        if (container.isEmpty()) return null
        val plist = "$container/Info.plist"
        return Cli.run("/usr/libexec/PlistBuddy", "-c", "Print :CFBundleExecutable", plist).stdout.trim().ifEmpty { null }
    }

    private fun isPhysical(id: String) = id.startsWith(dev.dockside.device.ios.Devicectl.PREFIX)

    fun stop() {
        _process.value?.destroyProcess()
    }

    override fun dispose() {
        streamJob?.cancel()
        stop()
    }

    companion object {
        private const val MAX_LINES = 5000

        fun getInstance(project: Project): NativeLogService = project.service()
    }
}
