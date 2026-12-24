package dev.dockside.core.settings

/** How the native app is built and the bundler started. */
enum class BuildMode(val label: String) {
    AUTO("Detect automatically"),
    EXPO("Expo CLI (expo run)"),
    REACT_NATIVE_CLI("React Native CLI (run-ios / run-android)"),
    CUSTOM("Custom commands"),
}

/**
 * Per-project settings (machine-specific). The JetBrains plugin stores these fields by name in the workspace
 * file, under the component name "DocksideSettings"; the daemon gets them from VS Code's configuration.
 */
class ProjectSettings {
    /** App root relative to the project directory; empty = detect. */
    var appRoot: String = ""
    var buildMode: BuildMode = BuildMode.AUTO
    /** A port set by the developer; 0 = automatic (see [autoMetroPort]). */
    var metroPort: Int = 0
    /** The port picked automatically last time, preferred again while it is free. */
    var autoMetroPort: Int = 0
    /** Settings format; 2 separates the automatic port from a port set by the developer. */
    var settingsVersion: Int = 1
    var useFingerprintCache: Boolean = true
    /** Custom build commands; the last stdout line must be the path of the built .app / .apk. */
    var customIosBuild: String = ""
    var customAndroidBuild: String = ""
    /** Custom fingerprint command; its last stdout line is the hash. */
    var customFingerprint: String = ""
    var metroEnv: MutableMap<String, String> = mutableMapOf()
    /** The chosen flavour; empty = the app config's default. */
    var flavor: String = ""
    /** Attach the IDE's JavaScript debugger whenever the app connects. */
    var autoAttachDebugger: Boolean = true
    /** Show where the screen is touched in recordings and the instant replay. */
    var showTouchesInRecordings: Boolean = true
    /** Cut the parts of a recording in which nothing moves to a second. */
    var shortenStillParts: Boolean = false

    /** Brings settings saved by an older version up to date. */
    fun migrated(): ProjectSettings = apply {
        if (settingsVersion < 2) {
            // Earlier versions saved their automatic choice as metroPort: keep it as a preference only.
            if (metroPort > 0 && autoMetroPort == 0) autoMetroPort = metroPort
            metroPort = 0
            settingsVersion = 2
        }
    }
}

/** Where a project's [ProjectSettings] are kept: read [state] each time, the host may replace it. */
interface SettingsStore {
    val state: ProjectSettings
}

class InMemorySettingsStore(override val state: ProjectSettings = ProjectSettings()) : SettingsStore
