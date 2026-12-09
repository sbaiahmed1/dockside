package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.editor.ClientDebugger
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.DebuggerProtocol
import dev.dockside.daemon.protocol.DebuggerState
import dev.dockside.daemon.protocol.DebuggerStatus
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.debugger.DebugService
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * The JavaScript debugger (requests `debugger.…`, event `debugger/state`). core's [DebugService] keeps the proxy and
 * attaches on each app connection when `autoAttachDebugger` is on; the extension's js-debug is the attached debugger.
 */
class DebuggerDomain(private val context: () -> DocksideContext) : Domain {
    override fun register(connection: RpcConnection) {
        connection.handle(DebuggerProtocol.attach) {
            DebugService.getInstance(context()).attachNow()
            Empty
        }
        connection.handle(DebuggerProtocol.detach) {
            DebugService.getInstance(context()).detach()
            Empty
        }
        connection.handle(DebuggerProtocol.sessionEnded) {
            (context().debugger as? ClientDebugger)?.ended(it.sessionId)
            Empty
        }
        connection.handle(DebuggerProtocol.getState) { state(context()) }
        connection.handle(DebuggerProtocol.status) {
            val proxy = DebugService.getInstance(context()).proxy
            DebuggerStatus(proxy?.port, proxy?.pausedEvents?.get() ?: 0, proxy?.recentCommands?.let { synchronized(it) { it.takeLast(60) } }.orEmpty())
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val debug = DebugService.getInstance(ctx)
        combine(debug.attached, RuntimeBridge.getInstance(ctx).state) { attached, bridge -> DebuggerState(attached, bridge is BridgeState.Connected) }
            .distinctUntilChanged()
            .onEach { events.send(DebuggerProtocol.state, it) }
            .launchIn(ctx.scope)
    }

    private fun state(ctx: DocksideContext) =
        DebuggerState(DebugService.getInstance(ctx).attached.value, RuntimeBridge.getInstance(ctx).state.value is BridgeState.Connected)
}
