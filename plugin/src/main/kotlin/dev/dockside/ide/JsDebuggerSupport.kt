package dev.dockside.ide

import com.intellij.openapi.project.Project
import dev.dockside.core.debug.AttachedDebugger

/** Implemented by the optional integration with the IDE's JavaScript debugger (dockside-debugger.xml). */
interface JsDebuggerSupport {
    /**
     * Starts a debug session connected to the DevTools endpoint at `127.0.0.1:[port]`;
     * [onStopped] runs when the session ends for any reason.
     */
    fun attach(project: Project, port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger
}
