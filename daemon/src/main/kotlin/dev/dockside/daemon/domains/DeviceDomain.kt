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
class DeviceDomain(private val context: () -> DocksideContext) : Domain {
    private fun manager() = DeviceManager.getInstance(context())

    private fun list(m: DeviceManager) = DeviceList(m.devices.value.map(Device::of), m.problems.value)

    /** Input goes to the streaming session, in order (DeviceManager.input). */
    private fun input(action: suspend (DeviceSession) -> Unit) {
        val m = manager()
        if (m.session.value == null) throw RpcException(RpcErrors.NO_DEVICE, "No device is running. Select one first.")
        m.input(action = action)
    }

    override fun register(connection: RpcConnection) {
        connection.handle(DeviceProtocol.list) { list(manager()) }
        connection.handle(DeviceProtocol.refresh) {
            manager().refresh().join()
            list(manager())
        }
        connection.handle(DeviceProtocol.getState) {
            val m = manager()
            DeviceState(m.selected.value?.let(Device::of), m.session.value?.let { Session.of(it, it.status.value) }, m.activity.value)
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
        connection.handle(DeviceProtocol.touch) { t ->
            val event = TouchEvent(TouchPhase.valueOf(t.phase.name), t.points.map { TouchPoint(it.x.coerceIn(0.0, 1.0), it.y.coerceIn(0.0, 1.0)) })
            input { it.touch(event) }
            Empty
        }
        connection.handle(DeviceProtocol.key) { k ->
            val key = when {
                k.key != null -> KeyInput.Special(SpecialKey.valueOf(k.key.name))
                !k.text.isNullOrEmpty() -> KeyInput.Text(k.text)
                else -> throw RpcException(RpcErrors.INVALID_PARAMS, "Give key or text.")
            }
            input { it.key(key) }
            Empty
        }
        connection.handle(DeviceProtocol.button) { b ->
            val button = HardwareButton.valueOf(b.button.name)
            input { it.button(button) }
            Empty
        }
        connection.handle(DeviceProtocol.rotate) { r ->
            val orientation = Orientation.valueOf(r.orientation.name)
            input { it.rotate(orientation) }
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
        m.session.flatMapLatest { s -> s?.status?.map { Session.of(s, it) } ?: flowOf(null) }
            .onEach { events.send(DeviceProtocol.session, SessionChanged(it)) }.launchIn(ctx.scope)
        m.activity.onEach { events.send(DeviceProtocol.activity, Activity(it)) }.launchIn(ctx.scope)
    }
}
