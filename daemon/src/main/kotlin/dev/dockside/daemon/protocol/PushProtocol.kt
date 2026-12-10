package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** A saved notification or link. [kind] "push" or "link"; [data] is JSON text. */
@Serializable
data class PushPreset(val name: String, val kind: String, val title: String = "", val body: String = "", val data: String = "{}", val url: String = "")

/** The app's URL scheme (app.json `expo.scheme`) and the presets: the saved ones, else a link to the scheme and "Order shipped". */
@Serializable
data class PushPresets(val scheme: String? = null, val presets: List<PushPreset>)

@Serializable
data class SavePushPresets(val presets: List<PushPreset>)

@Serializable
data class PushSendParams(val title: String, val body: String = "", val data: String = "{}")

/**
 * [ok] false: not sent, [how] says why. [notAllowed]: the iOS simulator refused because the app may not show notifications
 * (allow them with `deviceSettings.setPermission` NOTIFICATIONS, then send again).
 */
@Serializable
data class PushSent(val ok: Boolean, val how: String, val notAllowed: Boolean = false)

@Serializable
data class PushLink(val url: String)

/** Ship → Push & Links (docs/vscode/ship/push-and-links.md): notifications and deep links sent to the app. */
object PushProtocol {
    val presets = Method("push.presets", EMPTY, PushPresets.serializer())
    val savePresets = Method("push.savePresets", SavePushPresets.serializer(), EMPTY)
    val send = Method("push.send", PushSendParams.serializer(), PushSent.serializer())
    val openLink = Method("push.openLink", PushLink.serializer(), EMPTY)

    val all = listOf(presets, savePresets, send, openLink)
    val events = emptyList<dev.dockside.daemon.rpc.Event<*>>()
}
