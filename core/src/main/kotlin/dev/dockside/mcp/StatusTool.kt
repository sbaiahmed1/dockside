package dev.dockside.mcp

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.Os
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.SessionStatus
import dev.dockside.device.android.AndroidSdk
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.project.RunState
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.util.Cli
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.seconds

/** `rn_status`: whether what the other tools need is there, each line with what to do when it is not. `dockside_status` ends with it. */
internal object StatusTool {
    val tool = DocksideTools.tool("rn_status", "What the other tools need and whether it is there: the app in the project, the selected device, the running app, Xcode and the Android SDK.") { ctx, _ -> describe(ctx) }

    private suspend fun describe(ctx: DocksideContext): String {
        val devices = DeviceManager.getInstance(ctx)
        val runner = AppRunner.getInstance(ctx)
        val app = RnProjectDetector.detect(ctx)
        // Before the lines below, which look at the tools as they are now.
        val problems = devices.currentProblems()
        return listOfNotNull(
            if (app == null) "App: no React Native or Expo app found in this project. Open the app's own folder in the editor."
            else "App: ${app.name}" + listOfNotNull(app.reactNativeVersion?.let { "React Native $it" }, app.expoVersion?.let { "Expo $it" }).joinToString().let { if (it.isEmpty()) "" else " ($it)" },
            device(devices.selected.value, devices.session.value?.status?.value),
            running(runner.state.value, RuntimeBridge.getInstance(ctx).state.value is BridgeState.Connected),
            if (Os.isMac) xcode() else null,
            android(AndroidSdk.locate()),
        ).plus(problems.map { "Problem: $it" }).joinToString("\n")
    }

    internal fun device(selected: DeviceDescriptor?, status: SessionStatus?): String = if (selected == null) "Device: none selected. Pick one with rn_list_devices and rn_select_device." else "Device: ${selected.label}, " + when (status) {
        is SessionStatus.Streaming -> "shown."
        is SessionStatus.Failed -> "not shown: ${status.message}"
        is SessionStatus.Starting -> "starting."
        is SessionStatus.Closed, null -> "not shown. Show it with rn_select_device."
    }

    /** [connected]: also true of an app that was started outside Dockside. */
    internal fun running(state: RunState, connected: Boolean): String = "Running app: " + when {
        state is RunState.Working -> "being started (${state.step})."
        connected -> "connected."
        state is RunState.Failed -> "the last run failed: ${state.message}"
        state is RunState.Launched -> "launched, but not connected: the tools that read its JavaScript do not work. Is it a development build, and is Metro running?"
        else -> "not connected. Start it with rn_run_app."
    }

    private suspend fun xcode(): String = try {
        // Fails when only the Command Line Tools are selected, and says so.
        val r = Cli.run("xcodebuild", "-version", timeout = 10.seconds)
        xcode(r.exitCode, r.stdout, r.stderr)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        xcode(1, "", e.message.orEmpty())
    }

    internal fun xcode(exitCode: Int, stdout: String, stderr: String): String {
        val version = stdout.lineSequence().firstOrNull { it.startsWith("Xcode ") }?.trim()
        if (exitCode == 0 && version != null) return "Xcode: ${version.removePrefix("Xcode ")}"
        val why = stderr.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.removePrefix("xcode-select: error: ")
        return "Xcode: not usable${why?.let { " ($it)" }.orEmpty()}. iOS simulators need Xcode, selected with sudo xcode-select -s and the path of its Xcode.app."
    }

    internal fun android(sdk: AndroidSdk?): String = when {
        sdk == null -> "Android SDK: not found. Android devices need it: install it with Android Studio, or set ANDROID_HOME."
        !sdk.adb.canExecute() -> "Android SDK: ${sdk.root}, without adb. Install its Platform-Tools."
        // Dockside lists no Android device without it, phones included.
        !sdk.emulator.canExecute() -> "Android SDK: ${sdk.root}, without the emulator, which Dockside needs for any Android device. Install it with Android Studio's SDK Manager."
        else -> "Android SDK: ${sdk.root}"
    }
}
