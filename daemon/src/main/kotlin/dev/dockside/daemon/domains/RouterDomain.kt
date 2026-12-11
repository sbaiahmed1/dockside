package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changesFrom
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.Route
import dev.dockside.daemon.protocol.RouteList
import dev.dockside.daemon.protocol.RouterChanged
import dev.dockside.daemon.protocol.RouterProtocol
import dev.dockside.daemon.protocol.RouterState
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.router.RouterService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** The app's route, its known routes and navigation (requests `router.…`, event `router/changed`). */
class RouterDomain(private val context: () -> DocksideContext) : Domain {
    private fun router() = RouterService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(RouterProtocol.state) {
            val r = router()
            val dir = r.routesDirectory()
            // Read from the files now: the service's first scan may still be running.
            RouterState(r.current.value?.let(Route::of), if (dir != null) r.refreshRoutes() else r.routes.value, dir?.absolutePath)
        }
        connection.handle(RouterProtocol.open) { p ->
            if (p.target.isBlank()) throw RpcException(RpcErrors.INVALID_PARAMS, "Type a path, a link or route names.")
            router().open(p.target)
            Empty
        }
        connection.handle(RouterProtocol.back) {
            router().back()
            Empty
        }
        connection.handle(RouterProtocol.refreshRoutes) { RouteList(router().refreshRoutes()) }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        // Created now so the routes are read from the files before the app runs.
        val r = RouterService.getInstance(ctx)
        combine(r.current, r.routes) { current, routes -> RouterChanged(current?.let(Route::of), routes) }
            .changesFrom(RouterChanged(r.current.value?.let(Route::of), r.routes.value))
            .onEach { events.send(RouterProtocol.changed, it) }.launchIn(ctx.scope)
    }
}
