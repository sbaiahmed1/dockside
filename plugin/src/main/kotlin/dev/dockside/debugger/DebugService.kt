package dev.dockside.debugger

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.dockside.cdp.CdpProxy
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Implemented by the optional integration with the IDE's JavaScript debugger. */
interface JsDebuggerSupport {
    /**
     * Starts a debug session connected to the DevTools endpoint at `127.0.0.1:[port]`;
     * [onStopped] runs when the session ends for any reason.
     */
    fun attach(project: Project, port: Int, pageUrl: String, title: String, onStopped: () -> Unit): AttachedDebugger
}

interface AttachedDebugger {
    val isActive: Boolean
    fun stop()
}

/**
 * Keeps the IDE's JavaScript debugger attached to the running app through a [CdpProxy] that shares
 * the plugin's own DevTools connection.
 */
@Service(Service.Level.PROJECT)
class DebugService(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val _attached = MutableStateFlow(false)
    val attached: StateFlow<Boolean> = _attached.asStateFlow()

    /** Attach automatically whenever the app connects (Settings | Tools | Dockside). */
    var autoAttach: Boolean
        get() = dev.dockside.project.DocksideSettings.getInstance(project).state.autoAttachDebugger
        set(value) {
            dev.dockside.project.DocksideSettings.getInstance(project).state.autoAttachDebugger = value
        }

    var proxy: CdpProxy? = null
        private set
    private var debugger: AttachedDebugger? = null

    val isAvailable: Boolean get() = support() != null

    private var attachJob: kotlinx.coroutines.Job? = null

    init {
        scope.launch {
            RuntimeBridge.getInstance(project).state.collect { state ->
                // Attaching runs in its own job so a disconnect is never stuck behind it.
                attachJob?.cancel()
                when (state) {
                    is BridgeState.Connected -> if (autoAttach) attachJob = scope.launch { attach(state) }
                    BridgeState.Disconnected -> detach()
                }
            }
        }
    }

    private fun support(): JsDebuggerSupport? =
        ApplicationManager.getApplication().getService(JsDebuggerSupport::class.java)

    fun attachNow() {
        val state = RuntimeBridge.getInstance(project).state.value as? BridgeState.Connected ?: return
        scope.launch { attach(state) }
    }

    private suspend fun attach(state: BridgeState.Connected) {
        if (debugger?.isActive == true) return
        val support = support() ?: return
        val client = RuntimeBridge.getInstance(project).client ?: return
        detach()
        val newProxy = CdpProxy(client, state.target.title.ifEmpty { "React Native" }, pageUrl(state))
        proxy = newProxy
        thisLogger().info("Attaching the JavaScript debugger through proxy :${newProxy.port} to ${state.target.title}")
        try {
            debugger = withContext(Dispatchers.EDT) {
                support.attach(project, newProxy.port, pageUrl(state), state.target.deviceName ?: state.target.title) {
                    // The user stopped the session (or it failed): release the proxy, report detached.
                    if (proxy === newProxy) {
                        thisLogger().info("JavaScript debug session ended")
                        detach()
                    }
                }
            }
            _attached.value = true
            thisLogger().info("JavaScript debugger attached")
        } catch (e: Exception) {
            thisLogger().warn("Could not attach the JavaScript debugger", e)
            detach()
        }
    }

    private fun pageUrl(state: BridgeState.Connected) = "http://127.0.0.1:${state.port}/${CdpProxy.PAGE_ID}"

    fun detach() {
        val current = debugger
        debugger = null
        if (current != null || proxy != null) thisLogger().info("Detaching the JavaScript debugger (proxy :${proxy?.port})")
        if (current != null) ApplicationManager.getApplication().invokeLater { current.stop() }
        proxy?.close()
        proxy = null
        _attached.value = false
    }

    override fun dispose() = detach()

    companion object {
        fun getInstance(project: Project): DebugService = project.service()
    }
}
