package dev.dockside.health

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * The New Arch tab's content (the plugin's ArchitecturePanel): what the running app uses, what the project sets, its
 * libraries with native code (interop-only first) and the old-architecture APIs in its code, with the summary lines.
 */
data class ArchitectureReport(
    val running: Running?,
    val config: NewArchitecture.Config,
    val libraries: List<NewArchitecture.Library>,
    val legacyUses: List<NewArchitecture.LegacyUse>,
) {
    /** The runtime's `archInfo`. */
    data class Running(val fabric: Boolean, val turboModules: Boolean, val bridgeless: Boolean, val reactNative: String?)

    val summary: List<String>
        get() = listOf(
            runningLine(running),
            configLine(config),
            libraries.count { !it.support.ok }.let { n ->
                if (n == 0) "All ${libraries.size} libraries with native code support the New Architecture."
                else "$n of ${libraries.size} libraries with native code only run through the interop layer."
            },
            if (legacyUses.isEmpty()) "No old-architecture API in the app's code." else "${legacyUses.size} uses of old-architecture APIs in the app's code.",
        )

    companion object {
        /** Reads the project; [running] is the app's answer, null when it is not running. */
        fun read(root: File, running: Running?) = ArchitectureReport(
            running,
            NewArchitecture.config(root),
            NewArchitecture.libraries(root).sortedWith(compareBy({ it.support.ok }, { it.name })),
            NewArchitecture.legacyUses(root),
        )

        /** The runtime's `archInfo` answer, or null. */
        fun running(info: JsonObject?): Running? {
            info ?: return null
            fun on(key: String) = (info[key] as? JsonPrimitive)?.booleanOrNull == true
            return Running(on("fabric"), on("turboModules"), on("bridgeless"), (info["reactNative"] as? JsonPrimitive)?.contentOrNull)
        }

        fun runningLine(r: Running?): String {
            if (r == null) return "The app is not running: run it to see what it uses."
            fun mark(ok: Boolean) = if (ok) "✓" else "✗"
            return "Running${r.reactNative?.let { " React Native $it" }.orEmpty()}: Fabric ${mark(r.fabric)} · TurboModules ${mark(r.turboModules)} · Bridgeless ${mark(r.bridgeless)}"
        }

        fun configLine(config: NewArchitecture.Config): String = when {
            config.alwaysOn -> "React Native ${config.reactNative}: the old architecture was removed in 0.82, the New Architecture is always on."
            config.disabledSomewhere.isNotEmpty() -> "Turned off in ${config.disabledSomewhere.joinToString { it.where }} (React Native ${config.reactNative ?: "?"})."
            else -> "React Native ${config.reactNative ?: "?"}: the New Architecture is on" + (if (config.settings.isEmpty()) " (its default)." else ".")
        }
    }
}
