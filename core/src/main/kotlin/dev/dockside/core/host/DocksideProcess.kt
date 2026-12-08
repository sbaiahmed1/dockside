package dev.dockside.core.host

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.ConcurrentHashMap

/**
 * What one process shares between all its projects (IDE windows, workspace folders): a scope that lives as long
 * as Dockside does here, and the singletons made in it (the runtime's sockets, phone screens). When the host
 * shuts down, the singletons that are [AutoCloseable] are closed, newest first, then the scope is cancelled.
 */
object DocksideProcess {
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Dockside"))

    private val singletons = ConcurrentHashMap<Class<*>, Any>()
    private val order = ArrayList<Any>()

    init {
        Dockside.host.onShutdown(::close)
    }

    /** The one [T] of this process, made by [create] the first time. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> single(type: Class<T>, create: () -> T): T = singletons[type] as T? ?: synchronized(this) {
        singletons[type] as T? ?: create().also {
            singletons[type] = it
            order += it
        }
    }

    inline fun <reified T : Any> single(noinline create: () -> T): T = single(T::class.java, create)

    private fun close() {
        val closing = synchronized(this) { order.reversed().also { order.clear(); singletons.clear() } }
        for (s in closing) if (s is AutoCloseable) runCatching { s.close() }.onFailure { docksideLog().warn("Could not close $s", it) }
        scope.cancel()
    }
}
