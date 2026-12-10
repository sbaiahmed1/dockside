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
