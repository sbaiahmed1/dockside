package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changes
import dev.dockside.components.ComponentTreeService
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.Applied
import dev.dockside.daemon.protocol.BoxModel
import dev.dockside.daemon.protocol.LayoutBox
import dev.dockside.daemon.protocol.LayoutOverlay
import dev.dockside.daemon.protocol.LayoutProtocol
import dev.dockside.daemon.protocol.LayoutState
import dev.dockside.daemon.protocol.MaybeBoxModel
import dev.dockside.daemon.protocol.MaybeStyles
import dev.dockside.daemon.protocol.Rect
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.protocol.StyleProtocol
import dev.dockside.daemon.protocol.StyleTarget
import dev.dockside.daemon.protocol.Styles
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.overlay.LayoutOverlayService
import dev.dockside.router.RouterService
import dev.dockside.style.StyleService
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** The Styles tab and the Layout overlay (requests `style.…`, `layout.…`; events `style/target`, `layout/overlay`). */
class StyleDomain(private val context: () -> DocksideContext) : Domain {
    private fun styles() = StyleService.getInstance(context())
    private fun layout() = LayoutOverlayService.getInstance(context())

    /** Why the daemon cleared the selection, sent with the next `style/target`. */
    @Volatile
    private var clearedBecause: String? = null

    override fun register(connection: RpcConnection) {
        connection.handle(StyleProtocol.getTarget) { StyleTarget(styles().target.value) }
        connection.handle(StyleProtocol.select) { p ->
            styles().select(p.id)
            Empty
        }
        connection.handle(StyleProtocol.get) { p -> MaybeStyles(read(p.id)) }
        connection.handle(StyleProtocol.set) { p ->
            if (p.prop.isBlank()) throw RpcException(RpcErrors.INVALID_PARAMS, "Name the style property, such as padding.")
            Applied(runCatching { styles().set(p.id, p.prop.trim(), p.value?.trim()?.ifEmpty { null }) }.getOrDefault(false))
        }
        connection.handle(StyleProtocol.reset) { p ->
            val service = styles()
            val current = runCatching { service.get(p.id) }.getOrNull() ?: return@handle Applied(false)
            Applied(current.overrides.keys.map { runCatching { service.set(current.hostId, it, null) }.getOrDefault(false) }.all { it })
        }
        connection.handle(LayoutProtocol.getState) { state() }
        connection.handle(LayoutProtocol.setEnabled) { p ->
            val overlay = layout()
            overlay.setEnabled(p.on)
            if (p.on) overlay.refresh()
            state()
        }
        connection.handle(LayoutProtocol.boxModel) { p ->
            MaybeBoxModel(runCatching { layout().boxModel(p.id) }.getOrNull()?.let(BoxModel::of))
        }
    }

    private suspend fun read(id: Int): Styles? {
        val service = styles()
        val s = runCatching { service.get(id) }.getOrNull() ?: return null
        val location = runCatching { service.location(s) }.getOrNull()
        return Styles(s.hostId, s.element, s.style, s.overrides, s.owner, location?.let { SourceLocation(it.file, it.line, it.column) })
    }

    private fun state(): LayoutState {
        val overlay = layout()
        return LayoutState(overlay.enabled.value, overlay.overlay.value?.let(::overlayOf))
    }

    private fun overlayOf(o: dev.dockside.overlay.LayoutOverlay) =
        LayoutOverlay(o.boxes.map { LayoutBox(it.id, Rect.of(it.rect), it.depth) }, o.focus?.let(BoxModel::of))

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = StyleService.getInstance(ctx)
        service.target.onEach { id ->
            val reason = clearedBecause.takeIf { id == null }
            clearedBecause = null
            events.send(StyleProtocol.target, StyleTarget(id, reason))
        }.launchIn(ctx.scope)
        // The device changed screen and the selected element is gone: clear it rather than show a stale one.
        fun dropIfGone() {
            val id = service.target.value ?: return
            ctx.scope.launch {
                if (service.target.value == id && runCatching { service.get(id) }.getOrNull() == null && service.target.value == id) {
                    clearedBecause = "The device's screen changed: choose an element again."
                    service.select(null)
                }
            }
        }
        // On changes only: the values when this starts say nothing new, and a selection made before the collector
        // started would be dropped while no app is there to find it.
        ComponentTreeService.getInstance(ctx).tree.changes().onEach { dropIfGone() }.launchIn(ctx.scope)
        RouterService.getInstance(ctx).current.changes().onEach { dropIfGone() }.launchIn(ctx.scope)
        val overlay = LayoutOverlayService.getInstance(ctx)
        overlay.overlay.onEach { events.send(LayoutProtocol.overlay, LayoutState(overlay.enabled.value, it?.let(::overlayOf))) }.launchIn(ctx.scope)
    }
}
