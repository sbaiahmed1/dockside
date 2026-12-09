package dev.dockside.daemon.domains

import dev.dockside.components.ComponentTreeService
import dev.dockside.components.EditTarget
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.Component
import dev.dockside.daemon.protocol.ComponentDetailsResult
import dev.dockside.daemon.protocol.ComponentId
import dev.dockside.daemon.protocol.ComponentRef
import dev.dockside.daemon.protocol.ComponentsProtocol
import dev.dockside.daemon.protocol.EditKind
import dev.dockside.daemon.protocol.EditResult
import dev.dockside.daemon.protocol.Hook
import dev.dockside.daemon.protocol.MaybeDetails
import dev.dockside.daemon.protocol.Opened
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.protocol.Tree
import dev.dockside.daemon.protocol.TreeState
import dev.dockside.daemon.protocol.Value
import dev.dockside.daemon.protocol.Watching
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.style.StyleService
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** The app's React component tree (requests `components.…`, events `components/…`). */
class ComponentsDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = ComponentTreeService.getInstance(context())

    /** The client's owners: the service counts watchers by object, one per name. */
    private val owners = java.util.concurrent.ConcurrentHashMap<String, Any>()

    override fun register(connection: RpcConnection) {
        connection.handle(ComponentsProtocol.getTree) { state() }
        connection.handle(ComponentsProtocol.watch) { p ->
            if (p.owner.isBlank()) throw RpcException(RpcErrors.INVALID_PARAMS, "Name the view that watches.")
            service().setWatching(owners.getOrPut(p.owner) { Any() }, p.on)
            Watching(p.on)
        }
        connection.handle(ComponentsProtocol.setIncludeHost) { p ->
            service().includeHost = p.on
            Empty
        }
        connection.handle(ComponentsProtocol.refresh) {
            service().refresh()
            Empty
        }
        connection.handle(ComponentsProtocol.details) { p -> MaybeDetails(service().details(p.id)?.let(::details)) }
        connection.handle(ComponentsProtocol.select) { p ->
            StyleService.getInstance(context()).select(p.id)
            service().highlight(p.id)
            Empty
        }
        connection.handle(ComponentsProtocol.edit) { p ->
            val target = when (p.kind) {
                EditKind.PROP -> EditTarget.Prop
                EditKind.CLASS_STATE -> EditTarget.ClassState
                EditKind.HOOK -> EditTarget.Hook(p.index ?: throw RpcException(RpcErrors.INVALID_PARAMS, "A hook edit needs the hook's index."))
            }
            EditResult(service().edit(p.id, target, p.path, p.value))
        }
        connection.handle(ComponentsProtocol.open) { p ->
            val d = service().details(p.id) ?: return@handle Opened(false)
            Opened(service().open(d, p.usage))
        }
    }

    private fun state() = TreeState(service().tree.value?.let { t -> Tree(t.roots.map(Component::of), t.truncated) }, service().includeHost)

    private fun details(d: dev.dockside.components.ComponentDetails) = ComponentDetailsResult(
        id = d.id,
        name = d.name,
        key = d.key,
        host = d.host,
        props = d.props.map(Value::of),
        hooks = d.hooks.map { Hook(it.index, it.kind, Value.of(it.value)) },
        state = d.state?.map(Value::of),
        owners = d.owners.map { ComponentRef(it.id, it.name) },
        definition = d.location?.let { SourceLocation(it.file, it.line, it.column) },
        usage = d.usage?.let { SourceLocation(it.file, it.line, it.column) },
    )

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = ComponentTreeService.getInstance(ctx)
        // Every change, also the first tree after watching starts: a view waits for it.
        service.tree.onEach { events.send(ComponentsProtocol.tree, state()) }.launchIn(ctx.scope)
        service.reveal.onEach { events.send(ComponentsProtocol.reveal, ComponentId(it)) }.launchIn(ctx.scope)
    }
}
