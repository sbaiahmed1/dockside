package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changesFrom
import dev.dockside.daemon.events.changes
import dev.dockside.components.ComponentTreeService
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.AnimationClock
import dev.dockside.daemon.protocol.AnimationProtocol
import dev.dockside.daemon.protocol.AnimationState
import dev.dockside.daemon.protocol.Rect
import dev.dockside.daemon.protocol.TouchAreaItem
import dev.dockside.daemon.protocol.TouchAreaOpened
import dev.dockside.daemon.protocol.TouchAreas
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.overlay.AnimationService
import dev.dockside.overlay.ClockState
import dev.dockside.overlay.TouchArea
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Animations tab (requests `animation.…` and `touchAreas.…`, events `animation/clock` and `touchAreas/list`):
 * Reanimated's clock slowed, paused and stepped, and the touch areas the device view draws.
 */
class AnimationDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = AnimationService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(AnimationProtocol.state) { stateOf(context()) }
        connection.handle(AnimationProtocol.setSpeed) { p ->
            if (p.speed <= 0 || p.speed > 1) throw RpcException(RpcErrors.INVALID_PARAMS, "The speed is above 0 and at most 1.")
            clockOf(service().setSpeed(p.speed))
        }
        connection.handle(AnimationProtocol.setPaused) { p -> clockOf(service().setPaused(p.paused)) }
        connection.handle(AnimationProtocol.step) { p ->
            if (p.frames !in 1..600) throw RpcException(RpcErrors.INVALID_PARAMS, "Step 1 to 600 frames.")
            clockOf(service().step(p.frames))
        }
        connection.handle(AnimationProtocol.reset) { clockOf(service().reset()) }
        connection.handle(AnimationProtocol.setSlowNative) { p ->
            val service = service()
            service.slowNative = p.on
            // Turned off while slowed: Android's animations go back to their normal length now.
            if (!p.on) service.setSpeed(service.clock.value.speed)
            Empty
        }
        connection.handle(AnimationProtocol.setTouchAreasShown) { p ->
            service().showTouchAreas(p.on)
            Empty
        }
        connection.handle(AnimationProtocol.selectTouchArea) { p ->
            val area = p.id?.let { id -> service().areas.value.firstOrNull { it.id == id } }
            ComponentTreeService.getInstance(context()).showRect(area?.hit)
            Empty
        }
        connection.handle(AnimationProtocol.openTouchArea) { p ->
            val area = service().areas.value.firstOrNull { it.id == p.id }
                ?: return@handle TouchAreaOpened(false, "This touch area is no longer on the screen.")
            val location = service().location(area) ?: return@handle TouchAreaOpened(false, "No source location for ${area.name.ifEmpty { area.kind }}.")
            val opened = InspectorService.getInstance(context()).open(InspectedComponent(area.name, false, location))
            if (opened) TouchAreaOpened(true) else TouchAreaOpened(false, "${location.file} is not in this project.")
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = AnimationService.getInstance(ctx)
        service.clock.changes().onEach { events.send(AnimationProtocol.clock, clockOf(it)) }.launchIn(ctx.scope)
        combine(service.touchesShown, service.areas, DeviceManager.getInstance(ctx).selected) { _, _, _ -> touchAreasOf(ctx) }
            .changesFrom(touchAreasOf(ctx))
            .onEach { events.send(AnimationProtocol.touchAreas, it) }.launchIn(ctx.scope)
        // An emulator left slowed keeps its animation scale after VS Code closes: put it back.
        ctx.onClose {
            val c = service.clock.value
            if (c.speed != 1.0 || c.paused) runCatching { runBlocking { withTimeoutOrNull(3000) { service.reset() } } }
        }
    }

    companion object {
        fun clockOf(c: ClockState) = AnimationClock(c.speed, c.paused, c.frames, c.error)

        fun areaOf(a: TouchArea) = TouchAreaItem(a.id, Rect.of(a.frame), Rect.of(a.hit), a.kind, a.gestureHandler, a.enabled, a.name, a.width, a.height, a.hitWidth, a.hitHeight)

        fun touchAreasOf(ctx: DocksideContext): TouchAreas {
            val service = AnimationService.getInstance(ctx)
            val minimum = if (DeviceManager.getInstance(ctx).selected.value?.platform == DevicePlatform.ANDROID) 48.0 else 44.0
            return TouchAreas(service.touchesShown.value, service.areas.value.map(::areaOf), minimum)
        }

        fun stateOf(ctx: DocksideContext): AnimationState {
            val service = AnimationService.getInstance(ctx)
            return AnimationState(clockOf(service.clock.value), service.slowNative, touchAreasOf(ctx))
        }
    }
}
