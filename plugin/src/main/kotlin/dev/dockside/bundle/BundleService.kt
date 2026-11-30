package dev.dockside.bundle

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.Scripts
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** The bundle analysis of the running app (Bundle tab, MCP). */
@Service(Service.Level.PROJECT)
class BundleService(private val project: Project) {
    private val _analysis = MutableStateFlow<BundleAnalyzer.Analysis?>(null)
    val analysis: StateFlow<BundleAnalyzer.Analysis?> = _analysis.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    /** Builds the production bundle of the app that runs (same platform and entry) and analyzes it. */
    suspend fun analyze(): BundleAnalyzer.Analysis? {
        val client = RuntimeBridge.getInstance(project).client
        if (client == null) {
            _status.value = "Run the app first: the analysis builds the bundle it loads, for production."
            return null
        }
        val running = Scripts.bundleUrl(client)
        if (running == null) {
            _status.value = "The app's bundle URL is not known."
            return null
        }
        _status.value = "Building the production bundle (minified, without development code)…"
        return runCatching { withContext(Dispatchers.IO) { BundleAnalyzer.analyze(running) } }
            .onSuccess { _analysis.value = it; _status.value = null }
            .onFailure { _status.value = "The bundle could not be analyzed: $it (from $running)"; com.intellij.openapi.diagnostic.Logger.getInstance(BundleService::class.java).warn(it) }
            .getOrNull()
    }

    companion object {
        fun getInstance(project: Project): BundleService = project.service()
    }
}
