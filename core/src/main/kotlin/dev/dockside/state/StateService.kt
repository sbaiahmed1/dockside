package dev.dockside.state

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.runtime.RuntimeBridge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
class StateService(private val ctx: DocksideContext) {
    /** One changed value: its path ("clients", "list", 1), and the values before and after (absent when added or removed). */
    data class Change(val path: List<JsonElement>, val kind: String, val before: JsonElement?, val after: JsonElement?) {
        /** `clients.list[1]` */
        val pathText: String get() = path.fold("") { acc, k ->
            val p = k as? JsonPrimitive
            if (p != null && !p.isString) "$acc[${p.content}]" else if (acc.isEmpty()) p?.content.orEmpty() else "$acc.${p?.content}"
        }.ifEmpty { "(root)" }
    }

    /**
     * One change of a store: the action (or setState…), what it carried and what it changed.
     * [changeCount] can be more than [changes] when the list was cut.
     */
    data class Entry(val seq: Long, val time: Long, val label: String, val thunk: Boolean, val payload: JsonElement?, val changes: List<Change>, val changeCount: Int)

    /** [state] is the current state, as JSON (values JSON cannot hold are `{"__dockside": text}`). */
    data class Source(val id: String, val kind: String, val name: String, val canJump: Boolean, val state: String, val history: List<Entry>) {
        override fun toString() = "$name (${kind.replaceFirstChar { it.uppercase() }})"
    }

    private val bridge get() = RuntimeBridge.getInstance(ctx)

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
                    val changes = parse(e["diff"]?.jsonPrimitive?.contentOrNull) as? JsonArray
                    Entry(
                        seq = e.long("seq"),
                        time = e.long("t"),
                        label = e["label"]!!.jsonPrimitive.content,
                        thunk = (e["thunk"] as? JsonPrimitive)?.booleanOrNull == true,
                        payload = parse(e["payload"]?.jsonPrimitive?.contentOrNull),
                        changes = changes.orEmpty().map { c ->
                            val co = c.jsonObject
                            Change((co["p"] as? JsonArray).orEmpty(), co["k"]?.jsonPrimitive?.content ?: "changed", co["b"], co["a"])
                        },
                        changeCount = e.long("changes").toInt(),
                    )
                },
            )
        }
    }

    /** The state after [entry], as JSON (null when the app no longer has it). */
    suspend fun stateAt(source: Source, entry: Entry): String? = stateAt(source.id, entry.seq)

    /** The state of store [id] after its entry [seq], as JSON (null when the app no longer has it). */
    suspend fun stateAt(id: String, seq: Long): String? =
        (bridge.callAsync("stateAt", buildJsonObject { put("id", id); put("seq", seq) }) as? JsonPrimitive)?.contentOrNull

    /** Puts the store back to the state after [entry]. */
    suspend fun jump(source: Source, entry: Entry): Boolean = jump(source.id, entry.seq)

    /** Puts store [id] back to the state after its entry [seq]; false when it cannot (a Redux store made before Dockside connected). */
    suspend fun jump(id: String, seq: Long): Boolean =
        (bridge.callAsync("stateJump", buildJsonObject { put("id", id); put("seq", seq) }) as? JsonPrimitive)?.booleanOrNull == true

    /** React Query: refetch or invalidate the queries with [queryKey] (as JSON). */
    suspend fun query(source: Source, action: String, queryKey: String): Boolean = query(source.id, action, queryKey)

    /** React Query: refetch or invalidate the queries of client [id] with [queryKey] (as JSON). */
    suspend fun query(id: String, action: String, queryKey: String): Boolean =
        (bridge.callAsync("stateQuery", buildJsonObject { put("id", id); put("action", action); put("key", queryKey) }) as? JsonPrimitive)?.booleanOrNull == true

    private fun JsonArray?.orEmpty() = this?.toList() ?: emptyList()
    private fun parse(text: String?): JsonElement? = text?.takeIf { it.isNotBlank() }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
    private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull ?: 0L

    companion object : ServiceKey<StateService>(::StateService) {
    }
}
