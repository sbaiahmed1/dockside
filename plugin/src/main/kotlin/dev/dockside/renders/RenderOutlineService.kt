package dev.dockside.renders

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.str
import dev.dockside.inspector.NormalizedRect
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One component re-render, as a fraction of the app's root view. */
data class RenderOutline(val rect: NormalizedRect, val name: String, val count: Int, val timeMillis: Long)

/** Shows which components re-render ("render outlines"), with per-component render counts. */
@Service(Service.Level.PROJECT)
class RenderOutlineService(private val project: Project, private val scope: CoroutineScope) {
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val outlines = ArrayDeque<RenderOutline>()
    private val _version = MutableStateFlow(0L)
    /** Changes whenever new outlines arrive, so the view repaints. */
    val version: StateFlow<Long> = _version.asStateFlow()

    init {
        val bridge = RuntimeBridge.getInstance(project)
        // Re-enable after reloads and reconnects.
        bridge.onConnect { if (_enabled.value) runCatching { bridge.call("setRenderOutlines", JsonPrimitive(true)) } }
        scope.launch {
            bridge.messages.collect { message ->
                if (message.type == "renders" && _enabled.value) add(message.payload as? JsonObject ?: return@collect)
            }
        }
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        synchronized(outlines) { outlines.clear() }
        _version.value++
        scope.launch { runCatching { RuntimeBridge.getInstance(project).call("setRenderOutlines", JsonPrimitive(on)) } }
    }

    private fun add(payload: JsonObject) {
        val root = payload["root"] as? JsonObject ?: return
        val width = root["width"]?.jsonPrimitive?.doubleOrNull ?: return
        val height = root["height"]?.jsonPrimitive?.doubleOrNull ?: return
        if (width <= 0 || height <= 0) return
        val now = System.currentTimeMillis()
        val items = (payload["items"] as? JsonArray).orEmpty().mapNotNull { element ->
            val item = element.jsonObject
            val box = item["box"] as? JsonObject ?: return@mapNotNull null
            fun n(key: String) = box[key]?.jsonPrimitive?.doubleOrNull ?: 0.0
            RenderOutline(
                NormalizedRect(n("x") / width, n("y") / height, n("width") / width, n("height") / height),
                item["name"].str() ?: "?",
                item["count"]?.jsonPrimitive?.intOrNull ?: 1,
                now,
            )
        }
        synchronized(outlines) {
            outlines.addAll(items)
            while (outlines.size > 400) outlines.removeFirst()
        }
        _version.value++
    }

    /** Outlines still visible at [now], with their remaining opacity (0..1). */
    fun visible(now: Long = System.currentTimeMillis()): List<Pair<RenderOutline, Float>> = synchronized(outlines) {
        outlines.removeAll { now - it.timeMillis > FADE_MILLIS }
        outlines.map { it to (1f - (now - it.timeMillis).toFloat() / FADE_MILLIS).coerceIn(0f, 1f) }
    }

    private fun JsonArray?.orEmpty() = this?.toList() ?: emptyList()

    companion object {
        const val FADE_MILLIS = 900L
        fun getInstance(project: Project): RenderOutlineService = project.service()
    }
}
