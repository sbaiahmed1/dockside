package dev.dockside.components

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.inspector.InspectorService
import dev.dockside.inspector.NormalizedRect
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A React component in the app's tree. */
data class ComponentNode(val id: Int, val name: String, val key: String?, val host: Boolean, val children: List<ComponentNode>)

data class ComponentTree(val roots: List<ComponentNode>, val truncated: Boolean)

/** A value in a component's props, state or hooks; [path] addresses it for editing. */
data class ValueItem(
    val name: String,
    val kind: String,
    val preview: String,
    val path: List<JsonElement>,
    val editable: Boolean,
    val children: List<ValueItem>?,
)

data class HookItem(val index: Int, val kind: String, val value: ValueItem)

data class Owner(val id: Int, val name: String)

data class ComponentDetails(
    val id: Int,
    val name: String,
    val key: String?,
    val host: Boolean,
    val props: List<ValueItem>,
    val hooks: List<HookItem>,
    val state: List<ValueItem>?,
    val owners: List<Owner>,
    /** Where the component is defined (a line in its body). */
    val location: StackFrame?,
    /** Where it is used: the element its owner created, when that is project source. */
    val usage: StackFrame?,
)

/** Which part of a component an edit applies to. */
sealed interface EditTarget {
    data object Prop : EditTarget
    data class Hook(val index: Int) : EditTarget
    data object ClassState : EditTarget
}

/**
 * The running app's React component tree, read through the injected runtime: the tree, a
 * component's props, hooks and state, editing them, and highlighting a component on the device.
 * While watched (the Components tab is visible) the tree follows the app's renders.
 */
@Service(Service.Level.PROJECT)
class ComponentTreeService(private val project: Project, private val scope: CoroutineScope) {
    private val bridge get() = RuntimeBridge.getInstance(project)

    private val _tree = MutableStateFlow<ComponentTree?>(null)
    val tree: StateFlow<ComponentTree?> = _tree.asStateFlow()

    private val _highlight = MutableStateFlow<NormalizedRect?>(null)
    /** A component frame to outline on the device, as fractions of the screen. */
    val highlight: StateFlow<NormalizedRect?> = _highlight.asStateFlow()

    private val _reveal = MutableSharedFlow<Int>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Components to select in the tree (e.g. picked on the device). */
    val reveal: SharedFlow<Int> = _reveal.asSharedFlow()

    @Volatile var includeHost: Boolean = false
        set(value) {
            field = value
            refresh()
        }

    /** The panels showing the tree (Components, Styles): the app's renders are followed while any is. */
    private val watchers = java.util.Collections.synchronizedSet(mutableSetOf<Any>())
    private val watching get() = watchers.isNotEmpty()
    private var refreshJob: Job? = null
    private var highlightJob: Job? = null

    init {
        scope.launch {
            bridge.state.collect { state ->
                if (state is BridgeState.Connected) {
                    if (watching) startWatching()
                } else {
                    _tree.value = null
                }
            }
        }
        scope.launch {
            bridge.messages.collect { message -> if (message.type == "treeChanged" && watching) refresh() }
        }
    }

    /** Follow the app's renders while [owner] shows the tree. */
    fun setWatching(owner: Any, on: Boolean) {
        val before = watching
        if (on) watchers.add(owner) else watchers.remove(owner)
        if (watching == before) return
        if (watching) startWatching() else scope.launch { runCatching { bridge.call("watchTree", JsonPrimitive(false)) } }
    }

    private fun startWatching() {
        scope.launch {
            runCatching { bridge.call("watchTree", JsonPrimitive(true)) }
            refresh()
        }
    }

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val raw = runCatching { bridge.call("componentTree", buildJsonObject { put("host", includeHost) }) }
                .onFailure { thisLogger().debug("componentTree failed", it) }.getOrNull() as? JsonObject ?: return@launch
            _tree.value = parseTree(raw)
        }
    }

    suspend fun details(id: Int): ComponentDetails? {
        val raw = runCatching { bridge.call("componentDetails", buildJsonObject { put("id", id) }) }.getOrNull() as? JsonObject ?: return null
        return ComponentDetails(
            id = id,
            name = raw["name"].str() ?: "Anonymous",
            key = raw["key"].str(),
            host = raw["host"]?.jsonPrimitive?.booleanOrNull ?: false,
            props = (raw["props"] as? JsonArray).orEmpty().mapNotNull(::parseValue),
            hooks = (raw["hooks"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                HookItem(
                    o["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
                    o["kind"].str() ?: "Other",
                    parseValue(o["value"] ?: return@mapNotNull null) ?: return@mapNotNull null,
                )
            },
            state = (raw["state"] as? JsonArray)?.mapNotNull(::parseValue),
            owners = (raw["owners"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                Owner(o["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null, o["name"].str() ?: "Anonymous")
            },
            location = (raw["definition"] as? JsonObject)?.let { InspectorService.getInstance(project).location(it) },
            usage = InspectorService.getInstance(project).location(raw),
        )
    }

    /** Sets a value; [value] is JSON. Returns whether the app applied it. */
    suspend fun edit(id: Int, target: EditTarget, path: List<JsonElement>, value: JsonElement): Boolean {
        val args = buildJsonObject {
            put("id", id)
            put("path", JsonArray(path))
            put("value", value)
            if (target is EditTarget.Hook) put("index", target.index)
        }
        val method = when (target) {
            EditTarget.Prop -> "editProp"
            is EditTarget.Hook -> "editHookState"
            EditTarget.ClassState -> "editClassState"
        }
        val applied = runCatching { bridge.call(method, args) }.getOrNull()?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false
        if (applied) refresh()
        return applied
    }

    /** Outlines a component on the device for a few seconds. */
    fun highlight(id: Int) {
        highlightJob?.cancel()
        highlightJob = scope.launch {
            val raw = runCatching { bridge.call("componentFrame", buildJsonObject { put("id", id) }) }.getOrNull() as? JsonObject
            val frame = raw?.get("frame") as? JsonObject
            val root = raw?.get("root") as? JsonObject
            val rootW = root?.number("width") ?: 0.0
            val rootH = root?.number("height") ?: 0.0
            _highlight.value = if (frame != null && rootW > 0 && rootH > 0) {
                NormalizedRect(frame.number("x") / rootW, frame.number("y") / rootH, frame.number("width") / rootW, frame.number("height") / rootH)
            } else null
            delay(4000)
            _highlight.value = null
        }
    }

    /** Outlines a frame (fractions of the screen) on the device for a few seconds. */
    fun showRect(rect: NormalizedRect?) {
        highlightJob?.cancel()
        _highlight.value = rect
        if (rect != null) highlightJob = scope.launch {
            delay(4000)
            _highlight.value = null
        }
    }

    fun clearHighlight() {
        highlightJob?.cancel()
        _highlight.value = null
    }

    suspend fun open(details: ComponentDetails, usage: Boolean = false): Boolean {
        val location = (if (usage) details.usage else details.location) ?: details.usage ?: return false
        return InspectorService.getInstance(project).open(dev.dockside.inspector.InspectedComponent(details.name, details.host, location, details.id))
    }

    fun reveal(id: Int) {
        _reveal.tryEmit(id)
    }

    companion object {
        fun getInstance(project: Project): ComponentTreeService = project.service()

        fun parseTree(raw: JsonObject): ComponentTree = ComponentTree(
            roots = (raw["roots"] as? JsonArray).orEmpty().mapNotNull(::parseNode),
            truncated = raw["truncated"]?.jsonPrimitive?.booleanOrNull ?: false,
        )

        private fun parseNode(element: JsonElement): ComponentNode? {
            val o = element as? JsonObject ?: return null
            return ComponentNode(
                id = o["id"]?.jsonPrimitive?.intOrNull ?: return null,
                name = o["name"].str() ?: "Anonymous",
                key = o["key"].str(),
                host = o["host"]?.jsonPrimitive?.booleanOrNull ?: false,
                children = (o["children"] as? JsonArray).orEmpty().mapNotNull(::parseNode),
            )
        }

        fun parseValue(element: JsonElement): ValueItem? {
            val o = element as? JsonObject ?: return null
            return ValueItem(
                name = o["name"].str().orEmpty(),
                kind = o["kind"].str() ?: "other",
                preview = o["preview"].str().orEmpty(),
                path = (o["path"] as? JsonArray).orEmpty(),
                editable = o["editable"]?.jsonPrimitive?.booleanOrNull ?: false,
                children = (o["children"] as? JsonArray)?.mapNotNull(::parseValue),
            )
        }

        /**
         * What a developer typed, as JSON: valid JSON is taken as is (numbers, booleans, null,
         * objects, quoted strings); anything else is a string, when the value was a string.
         */
        fun parseInput(text: String, previousKind: String): JsonElement? {
            val trimmed = text.trim()
            val json = runCatching { dev.dockside.cdp.CdpClient.json.parseToJsonElement(trimmed) }.getOrNull()
            return when {
                json != null && !(previousKind == "string" && json is JsonPrimitive && !json.isString && !looksLiteral(trimmed)) -> json
                previousKind == "string" -> JsonPrimitive(text)
                else -> null
            }
        }

        private fun looksLiteral(text: String) = text == "null" || text == "true" || text == "false" || text.toDoubleOrNull() != null

        private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()
        private fun JsonObject.number(key: String): Double = (this[key] as? JsonPrimitive)?.doubleOrNull ?: 0.0
    }
}

/** Builds a JSON path element list from names typed as strings or numbers. */
fun jsonPath(vararg parts: Any): JsonArray = buildJsonArray { parts.forEach { add(if (it is Int) JsonPrimitive(it) else JsonPrimitive(it.toString())) } }
