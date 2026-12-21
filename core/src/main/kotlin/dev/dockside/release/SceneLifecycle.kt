package dev.dockside.release

import dev.dockside.release.Finding.Platform
import dev.dockside.release.Finding.Severity
import dev.dockside.util.Cli
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * The UIKit scene-based life cycle. Apple's TN3187: "In the next major release following iOS 26, UIScene
 * lifecycle will be required when building with the latest SDK; otherwise, your app won't launch." An app has
 * adopted it when its Info.plist has a UIApplicationSceneManifest with scene configurations, or when its app
 * delegate implements application(_:configurationForConnecting:options:).
 */
object SceneLifecycle {
    /** The first Xcode whose SDK requires the scene life cycle (iOS 27, the release after iOS 26). */
    const val REQUIRED_FROM_XCODE = 27
    const val TECH_NOTE = "https://developer.apple.com/documentation/technotes/tn3187-migrating-to-the-uikit-scene-based-life-cycle"

    /** How the app adopted the scene life cycle, or null when it has not. */
    fun adoption(app: AppFiles): String? {
        val manifest = app.infoPlist["UIApplicationSceneManifest"] as? Map<*, *>
        val configurations = manifest?.get("UISceneConfigurations") as? Map<*, *>
        if (configurations != null && configurations.values.any { (it as? List<*>)?.isNotEmpty() == true }) return "UIApplicationSceneManifest in Info.plist"
        val delegate = app.iosTarget?.walkTopDown()?.onEnter { it.name != "Pods" && it.name != "build" }
            ?.firstOrNull { it.isFile && it.extension in setOf("swift", "m", "mm") && it.readText().contains("configurationForConnecting") }
        return delegate?.let { "${it.name} implements configurationForConnecting" }
    }

    /** The release check: [xcodeMajor] is the major version of the selected Xcode, null when unknown. */
    fun finding(app: AppFiles, xcodeMajor: Int?): Finding {
        adoption(app)?.let { return Finding(Severity.OK, "App life cycle", Platform.IOS, "Scene-based life cycle ($it)") }
        val required = xcodeMajor != null && xcodeMajor >= REQUIRED_FROM_XCODE
        return Finding(if (required) Severity.ERROR else Severity.WARNING, "App life cycle", Platform.IOS,
            if (required) "Built with Xcode $xcodeMajor, the app won't launch: it doesn't use scenes" else "The app doesn't use the scene-based life cycle",
            "${advice(app)} Apple: apps built with the iOS 27 SDK (Xcode 27) don't launch unless they adopt the UIScene life cycle ($TECH_NOTE).",
            app.infoPlistFile)
    }

    /** What to do about it, for an Expo or a bare React Native app. */
    fun advice(app: AppFiles): String = if (app.isExpo)
        "Upgrade to an Expo SDK whose iOS template has a SceneDelegate, then regenerate the native project (npx expo prebuild --clean -p ios); for a hand-kept ios folder, follow the upgrade's native changes."
    else
        "Add a UIApplicationSceneManifest to Info.plist and a scene delegate that creates the window and starts React Native."

    /** The major version of the selected Xcode (`xcodebuild -version`), or null. */
    suspend fun xcodeMajor(): Int? = runCatching {
        Regex("""^Xcode (\d+)""", RegexOption.MULTILINE).find(Cli.run("xcodebuild", "-version", timeout = 20.seconds).stdout)?.groupValues?.get(1)?.toInt()
    }.getOrNull()
}
