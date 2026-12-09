package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.LogLine
import dev.dockside.daemon.protocol.LogLines
import dev.dockside.daemon.protocol.LogProtocol
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.logs.LogService
import dev.dockside.logs.NativeLogService
import dev.dockside.daemon.protocol.NativeNote
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** The app's JavaScript console (requests `log.…`, events `log/…`); lines go out in 100 ms batches while subscribed. */
class LogDomain(private val context: () -> DocksideContext) : Domain {
    override fun register(connection: RpcConnection) {
        connection.handle(LogProtocol.get) {
            LogLines(LogService.getInstance(context()).snapshot().map(LogLine::of), NativeLogService.getInstance(context()).note.value)
        }
        connection.handle(LogProtocol.clear) {
            LogService.getInstance(context()).clear()
            Empty
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val logs = LogService.getInstance(ctx)
        val send = events.batch(ctx.scope, LogProtocol.entries)
        logs.entries.onEach { send(LogLine.of(it)) }.launchIn(ctx.scope)
        logs.cleared.onEach { events.send(LogProtocol.cleared, Empty) }.launchIn(ctx.scope)
        NativeLogService.getInstance(ctx).note.onEach { events.send(LogProtocol.nativeNote, NativeNote(it)) }.launchIn(ctx.scope)
    }
}
