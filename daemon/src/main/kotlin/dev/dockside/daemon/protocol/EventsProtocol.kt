package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

@Serializable
data class Topics(val topics: List<String>)

object EventsProtocol {
    /** Starts the high-rate events among [Topics.topics] (`log/entries`, `network/requests`…). */
    val subscribe = Method("events.subscribe", Topics.serializer(), EMPTY)
    val unsubscribe = Method("events.unsubscribe", Topics.serializer(), EMPTY)
}
