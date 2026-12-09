package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * One changed value: its [path] from the state's root (keys, and numbers for list items), as text (`clients.list[1]`),
 * and the values before and after (absent when added or removed; values JSON cannot hold are `{"__dockside": text}`).
 */
@Serializable
data class StateChangeInfo(
    val path: List<JsonElement>,
    val pathText: String,
    /** "changed", "added" or "removed". */
    val kind: String,
    val before: JsonElement? = null,
    val after: JsonElement? = null,
)

/** One change of a store: the action (or setState, set, a cache event), what it carried and what it changed. */
@Serializable
data class StateEntryInfo(
    val seq: Long,
    val time: Long,
    val label: String,
    /** A Redux thunk: it changes nothing itself, the actions it dispatches do. */
    val thunk: Boolean,
    val payload: JsonElement? = null,
    val changes: List<StateChangeInfo>,
    /** More than [changes] when the list was cut. */
    val changeCount: Int,
)

/** A store of the app; [state] is its current state as JSON text, [history] oldest first. */
@Serializable
data class StateSourceInfo(
    val id: String,
    /** "redux", "zustand", "jotai" or "react-query". */
    val kind: String,
    val name: String,
    val canJump: Boolean,
    val state: String,
    val history: List<StateEntryInfo>,
)

/** The app's stores; [error] when the app is not connected. */
@Serializable
data class StateSources(val sources: List<StateSourceInfo>? = null, val error: String? = null)

@Serializable
data class StateEntryParams(val id: String, val seq: Long)

/** The state after an entry, as JSON text; null when the app no longer has it. */
@Serializable
data class StateJson(val json: String? = null, val error: String? = null)

@Serializable
data class StateQueryParams(
    val id: String,
    /** "refetch" or "invalidate". */
    val action: String,
    /** The query key as JSON, e.g. `["profile"]`. */
    val key: String,
)

@Serializable
data class StateResult(val ok: Boolean, val error: String? = null)

/** The app's Redux, Zustand, Jotai and React Query state (docs/vscode/understand/state.md). No events: views poll `state.list`. */
object StateProtocol {
    val list = Method("state.list", EMPTY, StateSources.serializer())
    val stateAt = Method("state.stateAt", StateEntryParams.serializer(), StateJson.serializer())

    /** Time travel: puts the store back to the state after the entry. */
    val jump = Method("state.jump", StateEntryParams.serializer(), StateResult.serializer())

    /** React Query: refetch or invalidate the queries with a key. */
    val query = Method("state.query", StateQueryParams.serializer(), StateResult.serializer())

    val all = listOf(list, stateAt, jump, query)
}
