package dev.dockside.project

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/** How the native app is built and the bundler started. */
enum class BuildMode(val label: String) {
    AUTO("Detect automatically"),
    EXPO("Expo CLI (expo run)"),
    REACT_NATIVE_CLI("React Native CLI (run-ios / run-android)"),
    CUSTOM("Custom commands"),
}

/** Per-project settings, stored in the workspace file (machine-specific). */
@Service(Service.Level.PROJECT)
@State(name = "DocksideSettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class DocksideSettings : PersistentStateComponent<DocksideSettings.State> {
    class State {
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
        /** The chosen flavour (see [FlavorDetector]); empty = the app config's default. */
        var flavor: String = ""
        /** Attach the IDE's JavaScript debugger whenever the app connects. */
        var autoAttachDebugger: Boolean = true
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        if (state.settingsVersion < 2) {
            // Earlier versions saved their automatic choice as metroPort: keep it as a preference only.
            if (state.metroPort > 0 && state.autoMetroPort == 0) state.autoMetroPort = state.metroPort
            state.metroPort = 0
            state.settingsVersion = 2
        }
        this.state = state
    }

    companion object {
        fun getInstance(project: Project): DocksideSettings = project.service()
    }
}
