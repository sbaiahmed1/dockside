package dev.dockside.memory

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog

/**
 * When the IDE runs low on memory, Dockside lets go of what it can do without or build again: the
 * instant replay, the network inspector's kept bodies, mapped stack frames and loaded design images.
 * What the user is looking at (the device, the logs, the request list) stays.
 */
class MemoryRelief(private val ctx: DocksideContext) {

    /** Lets go of what can be rebuilt (also used by tests). */
    fun relieve() {
        docksideLog().info("Memory is low: Dockside lets go of its replay, network bodies and caches")
        runCatching { dev.dockside.recording.RecordingService.getInstance(ctx).clearReplay() }
        runCatching { dev.dockside.network.NetworkService.getInstance(ctx).dropBodies() }
        runCatching { dev.dockside.runtime.RuntimeBridge.getInstance(ctx).symbolicator?.clear() }
        runCatching { dev.dockside.runtime.MirrorBridge.getInstance(ctx).symbolicator?.clear() }
        runCatching { dev.dockside.overlay.DesignOverlayService.getInstance(ctx).dropCache() }
    }

    companion object : ServiceKey<MemoryRelief>(::MemoryRelief) {
    }
}
