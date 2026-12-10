package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.PushPreset
import dev.dockside.daemon.protocol.PushPresets
import dev.dockside.daemon.protocol.PushProtocol
import dev.dockside.daemon.protocol.PushSent
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.settings.PushService

/** Ship → Push & Links (docs/vscode/ship/push-and-links.md): the plugin's PushService, presets kept per project. */
class PushDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = PushService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(PushProtocol.presets) {
            val s = service()
            PushPresets(s.scheme(), s.presets().map { PushPreset(it.name, it.kind, it.title, it.body, it.data, it.url) })
        }
        connection.handle(PushProtocol.savePresets) { p ->
            if (p.presets.any { it.name.isBlank() }) invalid("A preset needs a name.")
            if (p.presets.any { it.kind != "push" && it.kind != "link" }) invalid("A preset's kind is push or link.")
            service().savePresets(p.presets.map { PushService.Preset(it.name, it.kind, it.title, it.body, it.data, it.url) })
            Empty
        }
        connection.handle(PushProtocol.send) { p ->
            val sent = service().sendNotification(p.title, p.body, p.data)
            PushSent(sent.ok, sent.how, sent.notAllowed)
        }
        connection.handle(PushProtocol.openLink) { p ->
            val url = p.url.trim()
            if (!url.contains("://")) invalid("Type a URL with its scheme, such as expoapp://explore.")
            try {
                service().openLink(url)
            } catch (e: IllegalStateException) {
                throw RpcException(RpcErrors.INVALID_PARAMS, e.message ?: "Could not open $url.")
            }
            Empty
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) = Unit

    private fun invalid(message: String): Nothing = throw RpcException(RpcErrors.INVALID_PARAMS, message)
}
