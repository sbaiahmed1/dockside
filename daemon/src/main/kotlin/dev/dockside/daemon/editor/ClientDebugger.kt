package dev.dockside.daemon.editor

import dev.dockside.cdp.CdpProxy
import dev.dockside.core.debug.AttachedDebugger
import dev.dockside.core.debug.JsDebugger
import dev.dockside.daemon.protocol.DebugSessionId
import dev.dockside.daemon.protocol.DebugTarget
import dev.dockside.daemon.protocol.DebuggerProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * VS Code's js-debug as core's [JsDebugger]: the extension starts a session attached to the proxy
 * (`editor.startDebugging`) and reports its end (`debugger.sessionEnded`).
 */
class ClientDebugger(private val calls: ClientEditorCalls, private val root: File, private val scope: CoroutineScope) : JsDebugger {
    private val sessions = ConcurrentHashMap<String, Session>()

    override val isAvailable: Boolean get() = true

    override suspend fun attach(port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger {
        val target = DebugTarget("ws://127.0.0.1:$port/devtools/page/${CdpProxy.PAGE_ID}", port, title, root.path)
        val id = calls.ask(DebuggerProtocol.startDebugging, target)?.sessionId
            ?: throw IllegalStateException("VS Code did not start a debug session")
        return Session(id, onStopped).also { sessions[id] = it }
    }

    /** The extension's session [id] ended. */
    fun ended(id: String) {
        sessions.remove(id)?.let {
            it.active = false
            it.onStopped()
        }
    }

    private inner class Session(val id: String, val onStopped: () -> Unit) : AttachedDebugger {
        @Volatile var active = true
        override val isActive: Boolean get() = active

        override fun stop() {
            if (!active) return
            active = false
            sessions.remove(id)
            scope.launch { calls.ask(DebuggerProtocol.stopDebugging, DebugSessionId(id)) }
        }
    }
}
