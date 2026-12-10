package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class FindingSeverity { @SerialName("error") ERROR, @SerialName("warning") WARNING, @SerialName("info") INFO, @SerialName("ok") OK }

@Serializable
enum class FindingPlatform { @SerialName("ios") IOS, @SerialName("android") ANDROID, @SerialName("both") BOTH }

/** One result of a check; [file] is absolute, [line] 1-based (0 when unknown). */
@Serializable
data class ReleaseFinding(
    val severity: FindingSeverity,
    /** The group it is listed under: "Privacy manifest", "Permission texts"… */
    val area: String,
    val platform: FindingPlatform,
    val title: String,
    val detail: String = "",
    val file: String? = null,
    val line: Int = 0,
)

/**
 * The findings in the order they are shown (worst first, then by area and title), the notes under the summary,
 * and the summary ("3 errors, 2 warnings, 0 notes, 5 passed"); or why the checks could not run.
 */
@Serializable
data class ReleaseChecks(
    val findings: List<ReleaseFinding> = emptyList(),
    val notes: List<String> = emptyList(),
    val summary: String = "",
    val error: String? = null,
)

/** What the checks are doing now ("Building the production bundle…"), or null when idle. */
@Serializable
data class ReleaseStatus(val text: String? = null)

@Serializable
enum class AppSizeKind { @SerialName("apk") APK, @SerialName("aab") AAB, @SerialName("ipa") IPA, @SerialName("app") APP, @SerialName("xcarchive") XCARCHIVE }

/** A built app of the project; [modified] in milliseconds since the epoch. */
@Serializable
data class AppSizeBuild(val path: String, val kind: AppSizeKind, val modified: Long)

@Serializable
data class AppSizeBuilds(val builds: List<AppSizeBuild> = emptyList())

@Serializable
data class AppSizePath(val path: String)

/** A file of the app (its path inside it); sizes in bytes. */
@Serializable
data class AppSizeItem(val path: String, val compressed: Long, val raw: Long)

/** The files left out of a category after its first [AppSizeProtocol.ITEMS], summed. */
@Serializable
data class AppSizeMore(val count: Int, val compressed: Long, val raw: Long)

/** A category, largest first, with its largest files. */
@Serializable
data class AppSizeCategory(val name: String, val compressed: Long, val raw: Long, val items: List<AppSizeItem>, val more: AppSizeMore? = null)

@Serializable
data class AppSizeFact(val name: String, val value: String)

/**
 * A built app's size: compressed is about the download, raw about the install; [download] is, for an AAB, about
 * what Google Play sends one arm64 phone.
 */
@Serializable
data class AppSizeReport(
    val path: String,
    val kind: AppSizeKind,
    /** "APK", "Android App Bundle", "IPA", ".app", "Xcode archive". */
    val kindLabel: String,
    val compressed: Long,
    val raw: Long,
    val download: Long? = null,
    val categories: List<AppSizeCategory>,
    val notes: List<String> = emptyList(),
    val facts: List<AppSizeFact> = emptyList(),
)

/** The previous report of the same platform, as kept in `.dockside/size/<platform>.json`. */
@Serializable
data class AppSizeSnapshot(val file: String, val time: Long, val compressed: Long, val raw: Long, val categories: Map<String, Long>)

/** A report and the one it is compared with; or why the build could not be read. */
@Serializable
data class AppSizeResult(val report: AppSizeReport? = null, val previous: AppSizeSnapshot? = null, val error: String? = null)

/** Ship → Release → App Size (docs/vscode/ship/app-size.md), over core's ReleaseService and AppSize. */
object AppSizeProtocol {
    /** Items sent per category, as many as the plugin's tree shows; the rest are summed in [AppSizeCategory.more]. */
    const val ITEMS = 200

    /** The project's built apps: Gradle outputs, Xcode products and archives, IPAs, newest first. */
    val builds = Method("appSize.builds", EMPTY, AppSizeBuilds.serializer())

    /** Analyzes a built app, compares it with the platform's previous report and keeps this one. */
    val analyze = Method("appSize.analyze", AppSizePath.serializer(), AppSizeResult.serializer())

    /** The last report in this project, or an empty result when none was made since the daemon started. */
    val get = Method("appSize.get", EMPTY, AppSizeResult.serializer())

    /** The last report, sent whenever an analysis finishes (from any client, the MCP tool too). */
    val result = Event("appSize/result", AppSizeResult.serializer())

    val all = listOf(builds, analyze, get)
    val events = listOf(result)
}

/** The Ship → Release tab (docs/vscode/ship/store-checks.md, security-checks.md), over core's ReleaseService. */
object ReleaseProtocol {
    /** Reads the project (no device, no network) for what App Store Connect and Google Play check. */
    val storeChecks = Method("release.storeChecks", EMPTY, ReleaseChecks.serializer())

    /** The last store checks run in this project, or an empty result with no summary when none has run yet. */
    val getStoreChecks = Method("release.getStoreChecks", EMPTY, ReleaseChecks.serializer())

    /**
     * The project's files, then, when the app runs, its production bundle (built by Metro, traced through the
     * source map), its storage and the requests the network service recorded. Secrets are only ever sent shortened.
     */
    val securityChecks = Method("release.securityChecks", EMPTY, ReleaseChecks.serializer())

    /** The last security checks run in this project, or an empty result with no summary when none has run yet. */
    val getSecurityChecks = Method("release.getSecurityChecks", EMPTY, ReleaseChecks.serializer())

    /** What the checks are doing now, for a view opened during a run. */
    val getStatus = Method("release.getStatus", EMPTY, ReleaseStatus.serializer())

    /** The last store checks, sent whenever a run finishes (from any client, the MCP tool too). */
    val storeChecked = Event("release/storeChecks", ReleaseChecks.serializer())
    val securityChecked = Event("release/securityChecks", ReleaseChecks.serializer())
    val status = Event("release/status", ReleaseStatus.serializer())

    val all = listOf(storeChecks, getStoreChecks, securityChecks, getSecurityChecks, getStatus)
    val events = listOf(storeChecked, securityChecked, status)
}
