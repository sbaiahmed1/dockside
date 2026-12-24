package dev.dockside.daemon.protocol

import dev.dockside.core.settings.ProjectSettings
import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The protocol's version: renaming or removing a method, an event or a field changes it; adding does not. */
const val PROTOCOL_VERSION = 1

@Serializable
data class ClientInfo(val name: String, val version: String = "")

/**
 * The project settings the extension sends (VS Code's `dockside.*` settings, docs/vscode/foundations/settings.md).
 * A missing field keeps the default.
 */
/** How the app is built (core's BuildMode). */
@Serializable
enum class BuildMode { @SerialName("auto") AUTO, @SerialName("expo") EXPO, @SerialName("reactNativeCli") REACT_NATIVE_CLI, @SerialName("custom") CUSTOM }

@Serializable
data class SettingsParams(
    val appRoot: String? = null,
    val buildMode: BuildMode? = null,
    val metroPort: Int? = null,
    val useFingerprintCache: Boolean? = null,
    val customIosBuild: String? = null,
    val customAndroidBuild: String? = null,
    val customFingerprint: String? = null,
    val metroEnv: Map<String, String>? = null,
    /**
     * Only from extensions that kept the chosen flavour themselves (before the daemon remembered it): used while
     * the daemon has no choice of its own for the project.
     */
    val flavor: String? = null,
    val autoAttachDebugger: Boolean? = null,
    val showTouchesInRecordings: Boolean? = null,
    val shortenStillParts: Boolean? = null,
    /** The Node interpreter to run the project's CLIs with; empty or absent: the first `node` on PATH. */
    val nodePath: String? = null,
) {
    fun applyTo(settings: ProjectSettings): ProjectSettings = settings.apply {
        this@SettingsParams.appRoot?.let { appRoot = it }
        this@SettingsParams.buildMode?.let { buildMode = dev.dockside.core.settings.BuildMode.valueOf(it.name) }
        this@SettingsParams.metroPort?.let { metroPort = it }
        this@SettingsParams.useFingerprintCache?.let { useFingerprintCache = it }
        this@SettingsParams.customIosBuild?.let { customIosBuild = it }
        this@SettingsParams.customAndroidBuild?.let { customAndroidBuild = it }
        this@SettingsParams.customFingerprint?.let { customFingerprint = it }
        this@SettingsParams.metroEnv?.let { metroEnv = it.toMutableMap() }
        this@SettingsParams.flavor?.let { flavor = it }
        this@SettingsParams.autoAttachDebugger?.let { autoAttachDebugger = it }
        this@SettingsParams.showTouchesInRecordings?.let { showTouchesInRecordings = it }
        this@SettingsParams.shortenStillParts?.let { shortenStillParts = it }
    }

    companion object {
        /** Every setting as the daemon uses it now (no [flavor]: that is remembered, not a setting). */
        fun of(settings: ProjectSettings, nodePath: String) = SettingsParams(
            appRoot = settings.appRoot,
            buildMode = BuildMode.valueOf(settings.buildMode.name),
            metroPort = settings.metroPort,
            useFingerprintCache = settings.useFingerprintCache,
            customIosBuild = settings.customIosBuild,
            customAndroidBuild = settings.customAndroidBuild,
            customFingerprint = settings.customFingerprint,
            metroEnv = settings.metroEnv.toMap(),
            autoAttachDebugger = settings.autoAttachDebugger,
            showTouchesInRecordings = settings.showTouchesInRecordings,
            shortenStillParts = settings.shortenStillParts,
            nodePath = nodePath,
        )
    }
}

@Serializable
data class HelloParams(
    val protocol: Int,
    val client: ClientInfo,
    /** The app's folder (the workspace folder); the daemon's `--root` when left out. */
    val root: String? = null,
    val settings: SettingsParams = SettingsParams(),
    val os: String? = null,
)

@Serializable
data class SettingsUpdate(val settings: SettingsParams)

@Serializable
data class FrameSocket(val port: Int, val key: String)

@Serializable
data class HelloResult(
    val protocol: Int,
    val daemonVersion: String,
    /** Optional features this machine has: `ios`, `android`, `physicalIphone`, `mcp`. */
    val capabilities: List<String>,
    val frames: FrameSocket? = null,
    val runtimePort: Int? = null,
    val mcpPort: Int? = null,
    /** Why a platform is missing (no Xcode, no Android SDK), in the plugin's words. */
    val problems: List<String> = emptyList(),
)

object DaemonMethods {
    val hello = Method("daemon.hello", HelloParams.serializer(), HelloResult.serializer())
    val shutdown = Method("daemon.shutdown", EMPTY, EMPTY)
    /** Settings changed in VS Code; only the fields given change. They apply from the next Run or attach on. */
    val updateSettings = Method("settings.update", SettingsUpdate.serializer(), EMPTY)
    /** The settings the daemon uses now. */
    val getSettings = Method("settings.get", EMPTY, SettingsParams.serializer())
}
