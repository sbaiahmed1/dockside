package dev.dockside.core.debug

/**
 * The IDE's JavaScript debugger, attached to the app through Dockside's DevTools proxy. The JetBrains plugin
 * starts WebStorm's Chrome-protocol debugger; the daemon asks the VS Code extension to start js-debug.
 */
interface JsDebugger {
    /** False when the IDE has no JavaScript debugger (a JetBrains IDE without the JavaScript Debugger plugin). */
    val isAvailable: Boolean

    /**
     * Starts a debug session connected to the DevTools endpoint at `127.0.0.1:[port]`; [onStopped] runs when the
     * session ends for any reason. Throws when it cannot start.
     */
    suspend fun attach(port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger
}

interface AttachedDebugger {
    val isActive: Boolean
    fun stop()
}

/** For hosts without a debugger. */
object NoJsDebugger : JsDebugger {
    override val isAvailable: Boolean get() = false
    override suspend fun attach(port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger =
        throw UnsupportedOperationException("No JavaScript debugger in this IDE")
}
