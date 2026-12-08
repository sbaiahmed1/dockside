package dev.dockside.daemon.events

import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.RpcConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The daemon's events (docs/vscode/foundations/daemon-protocol.md, "Flows to messages"). Most go out as they
 * happen. High-rate ones are [gated]: sent only while the client subscribed to them (`events.subscribe`), and
 * [batch]ed so a burst becomes a few messages.
 */
class EventHub(private val connection: RpcConnection) {
    private val subscribed = ConcurrentHashMap.newKeySet<String>()

    fun subscribe(topics: Collection<String>) {
        subscribed += topics
    }

    fun unsubscribe(topics: Collection<String>) {
        subscribed -= topics.toSet()
    }

    fun isSubscribed(event: Event<*>): Boolean = event.name in subscribed

    fun <T> send(event: Event<T>, payload: T) {
        if (event.name in GATED && event.name !in subscribed) return
        connection.notify(event, payload)
    }

    /**
     * A sender that gathers items and sends them as one [event] every [periodMs] (nothing when nothing
     * came). Items that come while nobody is subscribed are dropped: the client asks for the current
     * list again when it subscribes.
     */
    fun <T> batch(scope: CoroutineScope, event: Event<List<T>>, periodMs: Long = 100): (T) -> Unit {
        val pending = ArrayList<T>()
        scope.launch {
            while (true) {
                delay(periodMs)
                val items = synchronized(pending) {
                    if (pending.isEmpty()) null else pending.toList().also { pending.clear() }
                } ?: continue
                send(event, items)
            }
        }
        return { item ->
            if (event.name in subscribed) synchronized(pending) { pending += item }
        }
    }

    companion object {
        /** Events sent only to a subscribed client. */
        val GATED = setOf("log/entries", "nativeLog/lines", "network/requests", "process/output")
    }
}
