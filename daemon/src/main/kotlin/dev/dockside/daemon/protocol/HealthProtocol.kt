package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/**
 * A problem in package.json or app.json of an Expo app. [kind] "version" (a range or the installed version does not
 * match the SDK; [expected] is the version to set), "pluginMissing" (a config plugin in app.json that is not
 * installed), "pluginNotListed" (an installed package whose config plugin is not in app.json; [key] is the package).
 */
@Serializable
data class HealthIssue(val kind: String, val file: String, val key: String, val message: String, val expected: String? = null, val error: Boolean = false)

/**
 * [root]: the folder of the package.json to check (an absolute path), the app's folder when absent. [packageJson] and
 * [appJson]: an editor's unsaved text, read in place of the files.
 */
@Serializable
data class HealthCheckParams(val root: String? = null, val packageJson: String? = null, val appJson: String? = null)

@Serializable
data class HealthIssues(val issues: List<HealthIssue>)

/** What the app uses now: installed versions where node_modules has them, else as declared. */
@Serializable
data class HealthVersions(val expo: String? = null, val reactNative: String? = null)

/** Expo Doctor: [state] idle, running, notExpo or done ([passed], [summary] "20/20 checks passed", the [output]). */
@Serializable
data class HealthDoctor(val state: String, val exitCode: Int? = null, val passed: Boolean? = null, val summary: String? = null, val output: String? = null)

/** A version to upgrade to: the newest release of one series ("58" for Expo SDK 58, "0.83" for React Native). */
@Serializable
data class HealthTarget(val version: String, val series: String, val recommended: Boolean, val latest: Boolean, val reactNative: String? = null)

/** Check for Newer Versions: [state] idle, loading, loaded or failed. [expo] tells Expo SDKs from React Native releases. */
@Serializable
data class HealthTargets(
    val state: String,
    val expo: Boolean? = null,
    val current: String? = null,
    val targets: List<HealthTarget> = emptyList(),
    val message: String? = null,
)

@Serializable
data class HealthChange(val name: String, val from: String, val to: String)

/** What upgrading to [target] changes. React Native's template diff is fetched with `health.nativeDiff` when [nativeDiffUrl] is set. */
@Serializable
data class HealthPlan(val target: String, val changes: List<HealthChange>, val notes: String, val nativeDiffUrl: String? = null)

/** The upgrade: [state] none, planning, ready, installing, installed ([ok]) or failed ([message]). */
@Serializable
data class HealthUpgrade(
    val state: String,
    val target: String? = null,
    val plan: HealthPlan? = null,
    val expo: Boolean? = null,
    val ok: Boolean? = null,
    val message: String? = null,
)

/** The install's output: [text] is appended, or replaces what was shown when [reset]. ANSI codes are removed. */
@Serializable
data class HealthOutput(val text: String, val reset: Boolean = false)

/** Everything the Health tab shows, for a tab opened later. */
@Serializable
data class HealthState(
    val versions: HealthVersions,
    val doctor: HealthDoctor,
    val targets: HealthTargets,
    val upgrade: HealthUpgrade,
    val output: String,
)

@Serializable
data class HealthTargetParams(val target: String)

@Serializable
data class HealthPackageJson(val packageJson: String)

@Serializable
data class HealthText(val text: String? = null)

/** Apply and Install: [started] false with the reason when there is no plan ready. */
@Serializable
data class HealthApplyResult(val started: Boolean, val message: String? = null)

/** Ship → Health (docs/vscode/ship/expo-health-upgrade.md), over core's ProjectHealth, ExpoDoctor, UpgradeAssistant and HealthService. */
object HealthProtocol {
    val get = Method("health.get", EMPTY, HealthState.serializer())

    /** The project's problems, offline (the editors' diagnostics); none outside an Expo app. */
    val check = Method("health.check", HealthCheckParams.serializer(), HealthIssues.serializer())
    val versions = Method("health.versions", EMPTY, HealthVersions.serializer())

    /** Starts `npx expo-doctor`; the report comes as `health/doctor`. */
    val runDoctor = Method("health.runDoctor", EMPTY, EMPTY)

    /** Starts reading newer versions from npm; they come as `health/targets`. */
    val checkVersions = Method("health.checkVersions", EMPTY, EMPTY)

    /** Starts planning the upgrade to one of the listed targets; the plan comes as `health/upgrade`. */
    val plan = Method("health.plan", HealthTargetParams.serializer(), EMPTY)
    val cancelPlan = Method("health.cancelPlan", EMPTY, EMPTY)

    /** The given package.json text with the ready plan's versions (the diff's right side); null without a plan. */
    val applied = Method("health.applied", HealthPackageJson.serializer(), HealthText.serializer())

    /** React Native's template diff of the plan; null when it has none. */
    val nativeDiff = Method("health.nativeDiff", EMPTY, HealthText.serializer())

    /** Writes the ready plan into package.json (one edit in the editor, saved), then installs; progress as `health/upgrade`. */
    val apply = Method("health.apply", EMPTY, HealthApplyResult.serializer())

    val doctor = Event("health/doctor", HealthDoctor.serializer())
    val targets = Event("health/targets", HealthTargets.serializer())
    val upgrade = Event("health/upgrade", HealthUpgrade.serializer())
    val installOutput = Event("health/installOutput", HealthOutput.serializer())

    val all = listOf(get, check, versions, runDoctor, checkVersions, plan, cancelPlan, applied, nativeDiff, apply)
    val events = listOf(doctor, targets, upgrade, installOutput)
}
