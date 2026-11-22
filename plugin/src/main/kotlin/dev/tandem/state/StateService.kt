package dev.tandem.state

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.tandem.runtime.RuntimeBridge
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The app's Redux, Zustand, Jotai and React Query state, with history and time travel. */
@Service(Service.Level.PROJECT)
class StateService(private val project: Project) {
    data class Entry(val seq: Long, val time: Long, val label: String, val state: String, val payload: String?)

    data class Source(val id: String, val kind: String, val name: String, val canJump: Boolean, val state: String, val history: List<Entry>) {
        override fun toString() = "$name (${kind.replaceFirstChar { it.uppercase() }})"
    }

    private val bridge get() = RuntimeBridge.getInstance(project)

    suspend fun list(): List<Source>? {
        val raw = bridge.callAsync("stateList", timeoutMillis = 20_000) as? JsonArray ?: return null
        return raw.map { element ->
            val o = element.jsonObject
            Source(
                id = o["id"]!!.jsonPrimitive.content,
                kind = o["kind"]!!.jsonPrimitive.content,
                name = o["name"]!!.jsonPrimitive.content,
                canJump = (o["canJump"] as? JsonPrimitive)?.booleanOrNull == true,
                state = o["state"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                history = (o["history"] as? JsonArray).orEmpty().map { h ->
                    val e = h.jsonObject
                    Entry(e.long("seq"), e.long("t"), e["label"]!!.jsonPrimitive.content, e["state"]?.jsonPrimitive?.contentOrNull.orEmpty(), e["payload"]?.jsonPrimitive?.contentOrNull)
                },
            )
        }
    }

    /** Puts the store back to the state after [entry]. */
    suspend fun jump(source: Source, entry: Entry): Boolean =
        (bridge.callAsync("stateJump", buildJsonObject { put("id", source.id); put("seq", entry.seq) }) as? JsonPrimitive)?.booleanOrNull == true

    /** React Query: refetch or invalidate the queries with [queryKey] (as JSON). */
    suspend fun query(source: Source, action: String, queryKey: String): Boolean =
        (bridge.callAsync("stateQuery", buildJsonObject { put("id", source.id); put("action", action); put("key", queryKey) }) as? JsonPrimitive)?.booleanOrNull == true

    private fun JsonArray?.orEmpty() = this?.toList() ?: emptyList()
    private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull ?: 0L

    companion object {
        fun getInstance(project: Project): StateService = project.service()
    }
}
