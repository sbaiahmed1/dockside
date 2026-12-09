package dev.dockside.daemon.domains

import dev.dockside.cdp.StackFrame
import dev.dockside.components.ComponentTreeService
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.FollowStatus
import dev.dockside.daemon.protocol.Highlight
import dev.dockside.daemon.protocol.InspectMode
import dev.dockside.daemon.protocol.InspectResult
import dev.dockside.daemon.protocol.InspectedItem
import dev.dockside.daemon.protocol.InspectorProtocol
import dev.dockside.daemon.protocol.Opened
import dev.dockside.daemon.protocol.Outline
import dev.dockside.daemon.protocol.Rect
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.ElementLocator
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.overlay.LayoutOverlayService
import dev.dockside.style.StyleService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** Inspect Element and Follow Editor Cursor (requests `inspector.…`, events `inspector/…`). */
class InspectorDomain(private val context: () -> DocksideContext) : Domain {
    private fun inspector() = InspectorService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(InspectorProtocol.getState) { InspectMode(inspector().mode.value) }
        connection.handle(InspectorProtocol.setMode) { p ->
            inspector().setMode(p.on)
            InspectMode(p.on)
        }
        connection.handle(InspectorProtocol.inspectAt) { p ->
            val ctx = context()
            val inspection = inspector().inspectAt(point(p.x, p.y)) ?: return@handle InspectResult()
            if (p.select && inspection.components.isNotEmpty()) {
                // As a click on the plugin's device panel: the native view picked goes to Styles, the component to Components.
                (inspection.components.firstOrNull { it.host && it.id != null } ?: inspection.components.firstOrNull { it.id != null })
                    ?.id?.let { StyleService.getInstance(ctx).select(it) }
                (inspection.primary ?: inspection.components.firstOrNull())?.id?.let { ComponentTreeService.getInstance(ctx).reveal(it) }
            }
            val components = inspection.components.map { c ->
                InspectedItem(c.id, c.name, c.host, c.location?.let { SourceLocation(it.file, it.line, it.column) })
            }
            val primary = inspection.primary?.let { inspection.components.indexOf(it) }?.takeIf { it >= 0 }
            InspectResult(inspection.highlight?.let(Rect::of), components, primary)
        }
        connection.handle(InspectorProtocol.hover) { p ->
            val ctx = context()
            val overlay = LayoutOverlayService.getInstance(ctx)
            if (p.x == null || p.y == null) {
                overlay.hovered = null
                return@handle Highlight()
            }
            val inspection = runCatching { inspector().inspectAt(point(p.x, p.y)) }.getOrNull()
            // The Layout overlay shows the box model of what is under the pointer.
            overlay.hovered = if (inspector().mode.value) inspection?.components?.firstOrNull { it.host && it.id != null }?.id else null
            Highlight(inspection?.highlight?.let(Rect::of))
        }
        connection.handle(InspectorProtocol.open) { p ->
            val l = p.location
            Opened(inspector().open(InspectedComponent(p.name, false, StackFrame(p.name, l.file, l.line, l.column))))
        }
        connection.handle(InspectorProtocol.locateJsx) { p ->
            if (p.line < 0 || p.column < 0) throw RpcException(RpcErrors.INVALID_PARAMS, "The line and column are 0-based.")
            ElementLocator.getInstance(context()).tagAtCursor(p.file, p.tagName, p.line, p.column)
            Empty
        }
        connection.handle(InspectorProtocol.setFollow) { p ->
            ElementLocator.getInstance(context()).following = p.on
            Empty
        }
    }

    private fun point(x: Double, y: Double): TouchPoint {
        if (x !in 0.0..1.0 || y !in 0.0..1.0) throw RpcException(RpcErrors.INVALID_PARAMS, "x and y are fractions of the screen, from 0 to 1.")
        return TouchPoint(x, y)
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val inspector = InspectorService.getInstance(ctx)
        inspector.mode.changes().onEach {
            // Out of Inspect, the Layout overlay's focus goes back to the Styles selection.
            if (!it) LayoutOverlayService.getInstance(ctx).hovered = null
            events.send(InspectorProtocol.mode, InspectMode(it))
        }.launchIn(ctx.scope)
        inspector.shown.changes().onEach { events.send(InspectorProtocol.shown, Outline(it?.let(Rect::of))) }.launchIn(ctx.scope)
        ComponentTreeService.getInstance(ctx).highlight.changes()
            .onEach { events.send(InspectorProtocol.highlight, Outline(it?.let(Rect::of))) }.launchIn(ctx.scope)
        ElementLocator.getInstance(ctx).status.changes()
            .onEach { events.send(InspectorProtocol.followStatus, FollowStatus(it)) }.launchIn(ctx.scope)
    }

    /**
     * The values after the one held now. Not drop(1): the collector starts later, and a change made by a request
     * in between would be the value dropped.
     */
    private fun <T> StateFlow<T>.changes(): Flow<T> {
        var last = value
        return filter { v -> (v != last).also { last = v } }
    }
}
