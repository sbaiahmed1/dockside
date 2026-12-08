package dev.dockside.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import dev.dockside.core.debug.AttachedDebugger
import dev.dockside.core.debug.JsDebugger
import dev.dockside.debugger.JsDebuggerSupport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The core's [JsDebugger] on the optional JavaScript Debugger integration (dockside-debugger.xml). */
class IntellijJsDebugger(private val project: Project) : JsDebugger {
    private fun support(): JsDebuggerSupport? = ApplicationManager.getApplication().getService(JsDebuggerSupport::class.java)

    override val isAvailable: Boolean get() = support() != null

    override suspend fun attach(port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger {
        val support = support() ?: throw UnsupportedOperationException("The JavaScript Debugger plugin is not installed")
        val session = withContext(Dispatchers.EDT) { support.attach(project, port, pageUrl, title, onStopped) }
        // Debug sessions are stopped on the UI thread.
        return object : AttachedDebugger {
            override val isActive: Boolean get() = session.isActive
            override fun stop() = ApplicationManager.getApplication().invokeLater { session.stop() }
        }
    }
}
