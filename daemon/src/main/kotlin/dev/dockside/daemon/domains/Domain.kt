package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.rpc.RpcConnection

/** The protocol side of one of core's services: its requests, and its flows turned into events. */
interface Domain {
    /** Registers the requests; they find the project through `Daemon.requireContext()`. */
    fun register(connection: RpcConnection)

    /** Starts the events for [ctx], once `daemon.hello` is answered; they stop with the project's scope. */
    fun start(ctx: DocksideContext, events: EventHub)
}
