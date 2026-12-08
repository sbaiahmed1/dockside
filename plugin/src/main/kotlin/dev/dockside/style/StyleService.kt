package dev.dockside.style

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.StackFrame
import dev.dockside.inspector.InspectorService
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Live style editing: the selected element's style, changed on the device. Writing it back to the JSX is the
 * IDE's part (StyleCodeWriter in the JetBrains plugin).
 */
@Service(Service.Level.PROJECT)
class StyleService(private val project: Project) {
    private val _target = MutableStateFlow<Int?>(null)

    /** The component whose style is shown (picked with the inspector, or in the Components tab). */
    val target: StateFlow<Int?> = _target.asStateFlow()

    fun select(id: Int?) {
        _target.value = id
    }

    data class Styles(val hostId: Int, val element: String, val style: Map<String, JsonElement>, val overrides: Map<String, JsonElement>, val owner: String?, val site: JsonObject?)

    suspend fun get(id: Int): Styles? {
        val raw = RuntimeBridge.getInstance(project).call("styleGet", buildJsonObject { put("id", id) }) as? JsonObject ?: return null
        return Styles(
            hostId = (raw["hostId"] as? JsonPrimitive)?.intOrNull ?: id,
            element = raw["element"]?.jsonPrimitive?.contentOrNull ?: "View",
            style = (raw["style"] as? JsonObject).orEmpty(),
            overrides = (raw["overrides"] as? JsonObject).orEmpty(),
            owner = (raw["owners"] as? kotlinx.serialization.json.JsonArray)?.firstOrNull()?.let { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull },
            site = raw["site"] as? JsonObject,
        )
    }

    /** Changes one property on the device (null: the app's own value again). */
    suspend fun set(id: Int, prop: String, value: String?): Boolean =
        (RuntimeBridge.getInstance(project).call("styleSet", buildJsonObject {
            put("id", id)
            put("prop", prop)
            if (value == null) put("value", JsonNull) else put("value", value)
        }) as? JsonPrimitive)?.contentOrNull == "true"

    /** Where the element is created in the project's code. */
    suspend fun location(styles: Styles): StackFrame? =
        styles.site?.let { InspectorService.getInstance(project).location(it) }?.takeIf { it.isProjectSource }

    private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()

    companion object {
        fun getInstance(project: Project): StyleService = project.service()

        /** A style value as JS source: numbers and booleans as they are, other text quoted. */
        fun jsValue(text: String): String {
            val t = text.trim()
            return when {
                t.matches(Regex("-?\\d+(\\.\\d+)?")) || t == "true" || t == "false" || t == "null" -> t
                t.startsWith("[") || t.startsWith("{") -> t
                t.startsWith("'") || t.startsWith("\"") -> t
                else -> "'" + t.replace("\\", "\\\\").replace("'", "\\'") + "'"
            }
        }
    }
}
