package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changes
import dev.dockside.core.host.DocksideContext
import dev.dockside.crash.CrashService
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.CrashList
import dev.dockside.daemon.protocol.CrashProtocol
import dev.dockside.daemon.protocol.CrashReport
import dev.dockside.daemon.protocol.CrashSummary
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * The app's native crashes (requests `crash.…`, event `crash/changed`). The service watches the app from the start: when
 * it stops answering after a launch, the new crash is announced as a notice with *Show Crash*.
 */
class CrashDomain(private val context: () -> DocksideContext) : Domain {
    private fun crashes() = CrashService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(CrashProtocol.list) { p ->
            if (p.refresh) crashes().refresh()
            CrashList(crashes().crashes.value.map(CrashSummary::of))
        }
        connection.handle(CrashProtocol.report) { p ->
            val crash = crashes().crashes.value.firstOrNull { it.id == p.id }
                ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No crash ${p.id} on this device: refresh the list.")
            CrashReport(crash.raw)
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        // Created now so its watcher runs before anyone opens the tab.
        CrashService.getInstance(ctx).crashes.changes()
            .onEach { list -> events.send(CrashProtocol.changed, CrashList(list.map(CrashSummary::of))) }.launchIn(ctx.scope)
    }
}
