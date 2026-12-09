package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.StateChangeInfo
import dev.dockside.daemon.protocol.StateEntryInfo
import dev.dockside.daemon.protocol.StateJson
import dev.dockside.daemon.protocol.StateProtocol
import dev.dockside.daemon.protocol.StateResult
import dev.dockside.daemon.protocol.StateSourceInfo
import dev.dockside.daemon.protocol.StateSources
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.state.StateService
import kotlinx.serialization.json.Json

/** The app's stores, their history and time travel (docs/vscode/understand/state.md). */
class StateDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = StateService.getInstance(context())

    private fun notConnected() = RuntimeBridge.getInstance(context()).client == null

    override fun register(connection: RpcConnection) {
        connection.handle(StateProtocol.list) {
            if (notConnected()) return@handle StateSources(error = NOT_CONNECTED)
            service().list()?.let { StateSources(it.map(::sourceOf)) } ?: StateSources(error = NOT_CONNECTED)
        }
        connection.handle(StateProtocol.stateAt) { p ->
            if (notConnected()) return@handle StateJson(error = NOT_CONNECTED)
            StateJson(service().stateAt(p.id, p.seq))
        }
        connection.handle(StateProtocol.jump) { p ->
            if (notConnected()) return@handle StateResult(false, NOT_CONNECTED)
            if (service().jump(p.id, p.seq)) StateResult(true) else StateResult(false, JUMP_HELP)
        }
        connection.handle(StateProtocol.query) { p ->
            if (p.action != "refetch" && p.action != "invalidate") return@handle StateResult(false, "Unknown query action: ${p.action}.")
            if (runCatching { Json.parseToJsonElement(p.key) }.isFailure) return@handle StateResult(false, "The query key is not JSON, e.g. [\"profile\"].")
            if (notConnected()) return@handle StateResult(false, NOT_CONNECTED)
            if (service().query(p.id, p.action, p.key)) StateResult(true) else StateResult(false, "This store is not a React Query client.")
        }
    }

    /** No events: views poll `state.list` while they follow the app, as the plugin does. */
    override fun start(ctx: DocksideContext, events: EventHub) = Unit

    companion object {
        const val NOT_CONNECTED = "The app is not connected. Run it first."

        /** As the plugin's StatePanel.JUMP_HELP. */
        const val JUMP_HELP = "Redux time travel needs the store made with Dockside connected: reload JavaScript (the store is made again, through Dockside's devtools hook)."

        fun sourceOf(s: StateService.Source) = StateSourceInfo(
            s.id, s.kind, s.name, s.canJump, s.state,
            s.history.map { e ->
                StateEntryInfo(
                    e.seq, e.time, e.label, e.thunk, e.payload,
                    e.changes.map { c -> StateChangeInfo(c.path, c.pathText, c.kind, c.before, c.after) },
                    e.changeCount,
                )
            },
        )
    }
}
