package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** A build on EAS: [artifact] is the download of a finished one, [error] why a failed one failed. */
@Serializable
data class EasBuild(
    val id: String,
    val platform: String,
    val status: String,
    val profile: String? = null,
    val appVersion: String? = null,
    val createdAt: String? = null,
    val artifact: String? = null,
    val error: String? = null,
)

/** An over-the-air update published with EAS Update. */
@Serializable
data class EasUpdate(
    val id: String,
    val group: String? = null,
    val branch: String? = null,
    val message: String? = null,
    val platform: String? = null,
    val createdAt: String? = null,
    val runtimeVersion: String? = null,
)

/** The Expo account the EAS CLI is logged in with; null when it is not. */
@Serializable
data class EasAccount(val account: String? = null)

/** The build profiles of the app's eas.json (empty without one). */
@Serializable
data class EasProfiles(val profiles: List<String>)

@Serializable
data class EasLimit(val limit: Int = 15)

/** Builds, or why there are none: the CLI's failures come back as [ok] false with its shortened reason. */
@Serializable
data class EasBuilds(val ok: Boolean, val builds: List<EasBuild> = emptyList(), val message: String? = null)

@Serializable
data class EasUpdates(val ok: Boolean, val updates: List<EasUpdate> = emptyList(), val message: String? = null)

/** [platform] ios, android or all; [profile] a build profile of eas.json. */
@Serializable
data class EasStartBuildParams(val platform: String, val profile: String)

@Serializable
data class EasPublishUpdateParams(val branch: String, val message: String)

/** Ship → EAS (docs/vscode/ship/eas.md), over core's EasService and the EAS CLI's JSON output. */
object EasProtocol {
    val whoami = Method("eas.whoami", EMPTY, EasAccount.serializer())
    val profiles = Method("eas.profiles", EMPTY, EasProfiles.serializer())
    val builds = Method("eas.builds", EasLimit.serializer(), EasBuilds.serializer())
    val updates = Method("eas.updates", EasLimit.serializer(), EasUpdates.serializer())

    /** Starts a build on EAS without waiting for it: the new builds. */
    val startBuild = Method("eas.startBuild", EasStartBuildParams.serializer(), EasBuilds.serializer())

    /** Publishes an update (can take minutes: the bundle is built first). */
    val publishUpdate = Method("eas.publishUpdate", EasPublishUpdateParams.serializer(), EasUpdates.serializer())

    /** Sent when the account found by `eas.whoami` changes. */
    val account = Event("eas/account", EasAccount.serializer())

    val all = listOf(whoami, profiles, builds, updates, startBuild, publishUpdate)
    val events = listOf(account)
}
