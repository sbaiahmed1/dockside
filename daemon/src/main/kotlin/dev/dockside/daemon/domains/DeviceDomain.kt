package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.Activity
import dev.dockside.daemon.protocol.Device
import dev.dockside.daemon.protocol.DeviceList
import dev.dockside.daemon.protocol.DeviceProtocol
import dev.dockside.daemon.protocol.DeviceState
import dev.dockside.daemon.protocol.SelectedDevice
import dev.dockside.daemon.protocol.Session
import dev.dockside.daemon.protocol.SessionChanged
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.device.DeviceManager
import dev.dockside.device.DeviceSession
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SpecialKey
import dev.dockside.device.StreamDemand
import dev.dockside.testing.FlowRecorder
import dev.dockside.testing.MirrorService
import dev.dockside.timeline.Lane
import dev.dockside.timeline.TimelineService
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/** Devices: the list, the selection, the session and the input (requests `device.…`, events `device/…`). */
class DeviceDomain(
    private val context: () -> DocksideContext,
    /** The panel shown or hidden, for the frame sockets ([dev.dockside.daemon.frames.FrameServer.setPanelVisible]). */
    private val panelVisible: (Boolean) -> Unit = {},
) : Domain {
    private fun manager() = DeviceManager.getInstance(context())

    private fun list(m: DeviceManager) = DeviceList(m.devices.value.map(Device::of), m.problems.value)

    /**
     * Input goes to the streaming session, in order (DeviceManager.input). With [mirror] it is also repeated on the
     * mirrored device as it is; touches and typing go there by element instead ([MirrorService]).
     */
    private fun input(mirror: Boolean = true, action: suspend (DeviceSession) -> Unit) {
        val m = manager()
        if (m.session.value == null) throw RpcException(RpcErrors.NO_DEVICE, "No device is running. Select one first.")
        m.input(mirror = mirror, action = action)
    }

    /** The mirror service, only while mirroring (it connects to the mirrored app when first asked for). */
    private fun mirroring(): MirrorService? = if (manager().mirror.value != null) MirrorService.getInstance(context()) else null

    override fun register(connection: RpcConnection) {
        connection.handle(DeviceProtocol.list) { list(manager()) }
        connection.handle(DeviceProtocol.refresh) {
            manager().refresh().join()
            list(manager())
        }
        connection.handle(DeviceProtocol.setPanelVisible) { p ->
            panelVisible(p.visible)
            Empty
        }
        connection.handle(DeviceProtocol.getState) {
            val m = manager()
            DeviceState(
                selected = m.selected.value?.let(Device::of),
                session = m.session.value?.let { Session.of(it, it.status.value) },
                activity = m.activity.value,
                mirror = m.mirror.value?.let { Session.of(it, it.status.value) },
                fullRate = StreamDemand.full,
            )
        }
        connection.handle(DeviceProtocol.select) { params ->
            val m = manager()
            val device = m.devices.value.firstOrNull { it.id == params.id }
                ?: run { m.refresh().join(); m.devices.value.firstOrNull { it.id == params.id } }
                ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No device ${params.id}.")
            m.select(device)
            Empty
        }
        connection.handle(DeviceProtocol.shutdown) {
            manager().shutdownSelected()?.join()
            Empty
        }
        connection.handle(DeviceProtocol.touch, inOrder = true) { t ->
            val event = TouchEvent(TouchPhase.valueOf(t.phase.name), t.points.map { TouchPoint(it.x.coerceIn(0.0, 1.0), it.y.coerceIn(0.0, 1.0)) })
            input(mirror = false) { it.touch(event) }
            touched(context(), event)
            Empty
        }
        connection.handle(DeviceProtocol.key, inOrder = true) { k ->
            val key = when {
                k.key != null -> KeyInput.Special(SpecialKey.valueOf(k.key.name))
                !k.text.isNullOrEmpty() -> KeyInput.Text(k.text)
                else -> throw RpcException(RpcErrors.INVALID_PARAMS, "Give key or text.")
            }
            input(mirror = false) { it.key(key) }
            mirroring()?.onKey(key)
            FlowRecorder.getInstance(context()).onKey(key)
            TimelineService.getInstance(context()).onKey(key)
            Empty
        }
        connection.handle(DeviceProtocol.button, inOrder = true) { b ->
            val button = HardwareButton.valueOf(b.button.name)
            input { it.button(button) }
            FlowRecorder.getInstance(context()).onButton(button)
            TimelineService.getInstance(context()).note(Lane.INPUT, "Button ${button.label}")
            Empty
        }
        connection.handle(DeviceProtocol.rotate) { r ->
            val session = manager().session.value ?: throw RpcException(RpcErrors.NO_DEVICE, "No device is running. Select one first.")
            if (!session.capabilities.rotation) throw RpcException(RpcErrors.INVALID_PARAMS, "${session.device.name} cannot be rotated.")
            val next: (Orientation) -> Orientation = when {
                r.orientation != null -> Orientation.valueOf(r.orientation.name).let { exact -> { exact } }
                r.turns != null -> { current -> Orientation.entries[Math.floorMod(current.ordinal + r.turns, Orientation.entries.size)] }
                else -> throw RpcException(RpcErrors.INVALID_PARAMS, "Give orientation or turns.")
            }
            // The turn is worked out from the orientation the device is in once earlier rotations ran.
            manager().turn(next)
            Empty
        }
        connection.handle(DeviceProtocol.fold) { f ->
            if (f.angle !in 0..180) throw RpcException(RpcErrors.INVALID_PARAMS, "The angle is 0 to 180.")
            val session = manager().session.value ?: throw RpcException(RpcErrors.NO_DEVICE, "No device is running. Select one first.")
            if (f.device != null && f.device != session.device.id) throw RpcException(RpcErrors.INVALID_PARAMS, "Another device was selected meanwhile: ${session.device.name}.")
            try {
                manager().fold(session, f.angle).await()
            } catch (e: UnsupportedOperationException) {
                throw RpcException(RpcErrors.INVALID_PARAMS, e.message.orEmpty())
            }
            Empty
        }
        connection.handle(DeviceProtocol.startMirror) { params ->
            val m = manager()
            val selected = m.selected.value ?: throw RpcException(RpcErrors.NO_DEVICE, "Select a device first.")
            if (params.id == selected.id) throw RpcException(RpcErrors.INVALID_PARAMS, "${selected.name} is already shown.")
            val device = m.devices.value.firstOrNull { it.id == params.id }
                ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No device ${params.id}.")
            m.startMirror(device)
            Empty
        }
        connection.handle(DeviceProtocol.stopMirror) {
            manager().stopMirror()
            Empty
        }
        connection.handle(DeviceProtocol.setViewport) { v ->
            manager().setViewport(v.width, v.height)
            Empty
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun start(ctx: DocksideContext, events: EventHub) {
        val m = DeviceManager.getInstance(ctx)
        combine(m.devices, m.problems) { devices, problems -> DeviceList(devices.map(Device::of), problems) }
            .onEach { events.send(DeviceProtocol.listChanged, it) }.launchIn(ctx.scope)
        m.selected.onEach { events.send(DeviceProtocol.selected, SelectedDevice(it?.let(Device::of))) }.launchIn(ctx.scope)
        m.session.flatMapLatest { s -> s?.let { combine(s.status, s.unfolded) { status, _ -> Session.of(s, status) } } ?: flowOf(null) }
            .onEach { events.send(DeviceProtocol.session, SessionChanged(it)) }.launchIn(ctx.scope)
        m.activity.onEach { events.send(DeviceProtocol.activity, Activity(it)) }.launchIn(ctx.scope)
        m.mirror.flatMapLatest { s -> s?.let { combine(s.status, s.unfolded) { status, _ -> Session.of(s, status) } } ?: flowOf(null) }
            .onEach { events.send(DeviceProtocol.mirror, SessionChanged(it)) }.launchIn(ctx.scope)
    }

    companion object {
        /**
         * What else follows a touch sent to the main device, whether it came as `device.touch` or over the frame
         * socket: the mirror (by element), the test being recorded, and the timeline. The touch itself goes to the
         * main device only, with `DeviceManager.input(mirror = false)`.
         */
        fun touched(ctx: DocksideContext, event: TouchEvent) {
            if (DeviceManager.getInstance(ctx).mirror.value != null) MirrorService.getInstance(ctx).onTouch(event)
            FlowRecorder.getInstance(ctx).onTouch(event)
            TimelineService.getInstance(ctx).onTouch(event)
        }
    }
}
