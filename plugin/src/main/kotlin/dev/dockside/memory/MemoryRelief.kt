package dev.dockside.memory

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.LowMemoryWatcher

/**
 * When the IDE runs low on memory, Dockside lets go of what it can do without or build again: the
 * instant replay, the network inspector's kept bodies, mapped stack frames and loaded design images.
 * What the user is looking at (the device, the logs, the request list) stays.
 */
@Service(Service.Level.PROJECT)
class MemoryRelief(private val project: Project) : Disposable {
    init {
        LowMemoryWatcher.register({ relieve() }, this)
    }

    /** Lets go of what can be rebuilt (also used by tests). */
    fun relieve() {
        thisLogger().info("Memory is low: Dockside lets go of its replay, network bodies and caches")
        runCatching { dev.dockside.recording.RecordingService.getInstance(project).clearReplay() }
        runCatching { dev.dockside.network.NetworkService.getInstance(project).dropBodies() }
        runCatching { dev.dockside.runtime.RuntimeBridge.getInstance(project).symbolicator?.clear() }
        runCatching { dev.dockside.runtime.MirrorBridge.getInstance(project).symbolicator?.clear() }
        runCatching { dev.dockside.overlay.DesignOverlayService.getInstance(project).dropCache() }
    }

    override fun dispose() {}

    companion object {
        fun getInstance(project: Project): MemoryRelief = project.service()
    }
}
