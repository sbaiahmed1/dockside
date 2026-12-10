package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** What the running app uses (the runtime's `archInfo`). */
@Serializable
data class ArchRunning(val fabric: Boolean, val turboModules: Boolean, val bridgeless: Boolean, val reactNative: String? = null)

/** A `newArchEnabled` setting: [where] it is, its [value] (null when it is not true or false). */
@Serializable
data class ArchSetting(val where: String, val value: Boolean? = null)

/** What the project sets. [alwaysOn]: React Native 0.82 or later. [disabledIn]: where it is turned off (none when always on). */
@Serializable
data class ArchConfig(val reactNative: String? = null, val alwaysOn: Boolean, val settings: List<ArchSetting>, val disabledIn: List<String>)

/** A dependency with native code. [support] EXPO_MODULE, CODEGEN, NITRO or INTEROP_ONLY; [ok] false for INTEROP_ONLY. */
@Serializable
data class ArchLibrary(val name: String, val version: String? = null, val support: String, val supportLabel: String, val ok: Boolean)

/** An old-architecture API in the app's code: [file] absolute, [line] 1-based, [column] 0-based (UTF-16, as VS Code's). */
@Serializable
data class ArchLegacyUse(val file: String, val line: Int, val column: Int, val api: String, val message: String)

/** The New Arch tab: [running] null when the app is not running; [summary] the lines both IDEs show. */
@Serializable
data class ArchReport(
    val running: ArchRunning? = null,
    val config: ArchConfig? = null,
    val libraries: List<ArchLibrary> = emptyList(),
    val legacyUses: List<ArchLegacyUse> = emptyList(),
    val summary: List<String> = emptyList(),
)

/** An editor's text to scan: [path] absolute. */
@Serializable
data class ArchScanParams(val path: String, val text: String)

@Serializable
data class ArchUses(val uses: List<ArchLegacyUse>)

object ArchProtocol {
    /** Reads the project and asks the running app; "No React Native app…" as the only summary line without an app. */
    val report = Method("arch.report", EMPTY, ArchReport.serializer())

    /** The old-architecture APIs in one file's text (the editors' hints). */
    val scanText = Method("arch.scanText", ArchScanParams.serializer(), ArchUses.serializer())

    val all = listOf(report, scanText)
    val events = emptyList<dev.dockside.daemon.rpc.Event<*>>()
}
