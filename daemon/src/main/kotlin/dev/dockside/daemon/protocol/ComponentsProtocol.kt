package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class Component(val id: Int, val name: String, val key: String? = null, val host: Boolean, val children: List<Component> = emptyList()) {
    companion object {
        fun of(n: dev.dockside.components.ComponentNode): Component = Component(n.id, n.name, n.key, n.host, n.children.map(::of))
    }
}

/** [truncated]: the runtime stopped at its limit (5000 components). */
@Serializable
data class Tree(val roots: List<Component>, val truncated: Boolean = false)

/** [tree] is absent while the app is not connected. */
@Serializable
data class TreeState(val tree: Tree? = null, val includeHost: Boolean = false)

/** A value of props, hooks or state; [path] addresses it for `components.edit`; [kind] is the runtime's (`string`, `object`, …). */
@Serializable
data class Value(
    val name: String,
    val kind: String,
    val preview: String,
    val path: List<JsonElement> = emptyList(),
    val editable: Boolean = false,
    val children: List<Value>? = null,
) {
    companion object {
        fun of(v: dev.dockside.components.ValueItem): Value = Value(v.name, v.kind, v.preview, v.path, v.editable, v.children?.map(::of))
    }
}

/** A hook: [index] in the component's hooks, [kind] such as `State`, `Reducer`, `Memo`, `Ref`. */
@Serializable
data class Hook(val index: Int, val kind: String, val value: Value)

@Serializable
data class ComponentRef(val id: Int, val name: String)

@Serializable
data class ComponentDetailsResult(
    val id: Int,
    val name: String,
    val key: String? = null,
    val host: Boolean,
    val props: List<Value> = emptyList(),
    val hooks: List<Hook> = emptyList(),
    /** A class component's state. */
    val state: List<Value>? = null,
    /** "Rendered by": the owners, closest first. */
    val owners: List<ComponentRef> = emptyList(),
    /** Where the component is defined. */
    val definition: SourceLocation? = null,
    /** Where it is used: the JSX that created it, when that is project source. */
    val usage: SourceLocation? = null,
)

@Serializable
data class MaybeDetails(val details: ComponentDetailsResult? = null)

@Serializable
data class ComponentId(val id: Int)

@Serializable
data class Watch(val owner: String, val on: Boolean)

@Serializable
data class Watching(val watching: Boolean)

@Serializable
enum class EditKind { @SerialName("prop") PROP, @SerialName("hook") HOOK, @SerialName("classState") CLASS_STATE }

/** [index]: the hook's, for [kind] `hook`. [value] is JSON. */
@Serializable
data class EditValue(val id: Int, val kind: EditKind, val index: Int? = null, val path: List<JsonElement>, val value: JsonElement)

@Serializable
data class EditResult(val applied: Boolean)

/** [usage]: open where the component is used instead of where it is defined. */
@Serializable
data class OpenComponent(val id: Int, val usage: Boolean = false)

object ComponentsProtocol {
    val getTree = Method("components.getTree", EMPTY, TreeState.serializer())

    /** The tree follows the app's renders while any owner (a view showing it) watches. */
    val watch = Method("components.watch", Watch.serializer(), Watching.serializer())
    val setIncludeHost = Method("components.setIncludeHost", Following.serializer(), EMPTY)
    val refresh = Method("components.refresh", EMPTY, EMPTY)
    val details = Method("components.details", ComponentId.serializer(), MaybeDetails.serializer())

    /** As a selection in the plugin's tree: outlined on the device for 4 s (`inspector/highlight`) and shown in Styles. */
    val select = Method("components.select", ComponentId.serializer(), EMPTY)
    val edit = Method("components.edit", EditValue.serializer(), EditResult.serializer())
    val open = Method("components.open", OpenComponent.serializer(), Opened.serializer())

    val all = listOf(getTree, watch, setIncludeHost, refresh, details, select, edit, open)

    val tree = Event("components/tree", TreeState.serializer())

    /** A component to select in the tree: picked on the device or found from the editor's cursor. */
    val reveal = Event("components/reveal", ComponentId.serializer())

    val events = listOf(tree, reveal)
}
