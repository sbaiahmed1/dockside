package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

// The JavaScript debugger (docs/vscode/run-debug/debugger.md). The daemon keeps a DevTools proxy per app connection
// and asks the extension to attach js-debug to it (editor.startDebugging); the extension tells it when the session ends.

/** A proxy for the extension's debugger to attach to. */
@Serializable
data class DebugTarget(
    /** `ws://127.0.0.1:<port>/devtools/page/<id>`, js-debug's `websocketAddress`. */
    val webSocketUrl: String,
    val port: Int,
    /** The device's or the app's name, for the session's name. */
    val title: String,
    /** The app's folder: js-debug's `cwd`. */
    val appRoot: String,
)

/** A debug session the extension started; null [sessionId] when it could not start one. */
@Serializable
data class DebugSession(val sessionId: String? = null)

@Serializable
data class DebugSessionId(val sessionId: String)

@Serializable
data class DebuggerState(
    /** A debug session is attached to the app. */
    val attached: Boolean,
    /** The app is connected, so Attach Debugger can attach. */
    val canAttach: Boolean,
)

/** What the proxy saw, for diagnosing a debugger that does not stop. */
@Serializable
data class DebuggerStatus(val port: Int? = null, val pausedEvents: Int = 0, val recentCommands: List<String> = emptyList())

object DebuggerProtocol {
    /** Attaches now (Attach Debugger), whatever `autoAttachDebugger` says; nothing when already attached. */
    val attach = Method("debugger.attach", EMPTY, EMPTY)
    /** Ends the session and closes the proxy; the app keeps running. */
    val detach = Method("debugger.detach", EMPTY, EMPTY)
    /** The extension's session ended (stopped by the user, or failed). */
    val sessionEnded = Method("debugger.sessionEnded", DebugSessionId.serializer(), EMPTY)
    val getState = Method("debugger.getState", EMPTY, DebuggerState.serializer())
    val status = Method("debugger.status", EMPTY, DebuggerStatus.serializer())

    val state = Event("debugger/state", DebuggerState.serializer())

    // Reverse requests.
    val startDebugging = Method("editor.startDebugging", DebugTarget.serializer(), DebugSession.serializer())
    val stopDebugging = Method("editor.stopDebugging", DebugSessionId.serializer(), EMPTY)
}
