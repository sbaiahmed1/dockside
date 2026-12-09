package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.FlavorProtocol
import dev.dockside.daemon.protocol.FlavorState
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.project.FlavorService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** Build flavours: core's FlavorService (requests `flavor.…`, event `flavor/changed`). */
class FlavorDomain(private val context: () -> DocksideContext) : Domain {
    override fun register(connection: RpcConnection) {
        connection.handle(FlavorProtocol.list) {
            val flavors = FlavorService.getInstance(context())
            if (it.refresh) flavors.refresh()
            FlavorState.of(flavors.flavors.value, flavors.selectedName.value)
        }
        connection.handle(FlavorProtocol.select) {
            val flavors = FlavorService.getInstance(context())
            flavors.choose(it.name)
            FlavorState.of(flavors.flavors.value, flavors.selectedName.value)
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val flavors = FlavorService.getInstance(ctx)
        combine(flavors.flavors, flavors.selectedName, FlavorState::of).distinctUntilChanged()
            .onEach { events.send(FlavorProtocol.changed, it) }.launchIn(ctx.scope)
        ctx.scope.launch { flavors.refresh() }
    }
}
