package dev.dockside.overlay

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.str
import dev.dockside.inspector.NormalizedRect
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A view's four sides, in points; null for a side set to something without a length ("auto"). */
data class Edges(val top: Double?, val right: Double?, val bottom: Double?, val left: Double?) {
    fun isZero() = listOf(top, right, bottom, left).all { it == null || it == 0.0 }
    override fun toString(): String {
        fun f(v: Double?) = v?.let(::points) ?: "auto"
        val all = listOf(top, right, bottom, left)
        return when {
            all.distinct().size == 1 -> f(top)
            top == bottom && left == right -> "${f(top)} ${f(left)}"
            else -> all.joinToString(" ") { f(it) }
        }
    }
}

fun points(v: Double): String = if (Math.abs(v - Math.rint(v)) < 0.05) Math.rint(v).toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", v)

data class FlexLayout(val direction: String, val justify: String, val align: String, val wrap: String, val gap: Double?, val rowGap: Double?, val columnGap: Double?) {
    val row get() = direction.startsWith("row")
    /** The gap between children along the main axis (rowGap/columnGap win over gap). */
    val mainGap get() = (if (row) columnGap else rowGap) ?: gap
}

/** The box model of one view: its frame (in points and as screen fractions) and its sides. */
data class BoxModel(
    val id: Int,
    val name: String,
    val element: String,
    val frame: NormalizedRect,
    val width: Double,
    val height: Double,
    val margin: Edges,
    val padding: Edges,
    val border: Edges,
    val flex: FlexLayout?,
    val children: List<NormalizedRect>,
    /** Points per screen fraction, horizontally and vertically, to turn sides into fractions. */
    val rootWidth: Double,
    val rootHeight: Double,
)

data class LayoutBox(val id: Int, val rect: NormalizedRect, val depth: Int)

data class LayoutOverlay(val boxes: List<LayoutBox>, val focus: BoxModel?)

/**
 * The Layout overlay: thin outlines of every view on the screen and, for the element chosen in the
 * Styles tab (or under the pointer in Inspect mode), its margin, border, padding and flex layout.
 * It follows the app while shown (scrolling, animations, re-renders).
 */
@Service(Service.Level.PROJECT)
class LayoutOverlayService(private val project: Project, private val scope: CoroutineScope) {
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _overlay = MutableStateFlow<LayoutOverlay?>(null)
    val overlay: StateFlow<LayoutOverlay?> = _overlay.asStateFlow()

    /** The element under the pointer in Inspect mode: shown instead of the selection while set. */
    @Volatile
    var hovered: Int? = null
        set(value) {
            if (field == value) return
            field = value
            refreshSoon()
        }

    private var polling: Job? = null

    init {
        scope.launch { dev.dockside.style.StyleService.getInstance(project).target.collect { refreshSoon() } }
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        polling?.cancel()
        if (!on) {
            _overlay.value = null
            return
        }
        polling = scope.launch {
            while (isActive) {
                refresh()
                delay(POLL_MILLIS)
            }
        }
    }

    private fun refreshSoon() {
        if (_enabled.value) scope.launch { refresh() }
    }

    /** The focus: the hovered element, else the element selected in the Styles tab. */
    private fun focus(): Int? = hovered ?: dev.dockside.style.StyleService.getInstance(project).target.value

    suspend fun refresh(): LayoutOverlay? {
        val focus = focus()
        val args = buildJsonObject { if (focus != null) put("focus", focus) else put("focus", JsonNull) }
        val raw = runCatching { RuntimeBridge.getInstance(project).call("layoutOverlay", args) }.getOrNull() as? JsonObject
        val parsed = raw?.let(::parse)
        if (_enabled.value) _overlay.value = parsed
        return parsed
    }

    /** One element's box model (the Styles tab's diagram), whether the overlay is shown or not. */
    suspend fun boxModel(id: Int): BoxModel? {
        val raw = runCatching { RuntimeBridge.getInstance(project).call("boxModel", buildJsonObject { put("id", id) }) }.getOrNull() as? JsonObject
        return raw?.let(::parse)?.focus
    }

    companion object {
        const val POLL_MILLIS = 400L

        fun getInstance(project: Project): LayoutOverlayService = project.service()

        fun parse(raw: JsonObject): LayoutOverlay? {
            val root = raw["root"] as? JsonObject ?: return null
            val w = root["width"]?.jsonPrimitive?.doubleOrNull ?: return null
            val h = root["height"]?.jsonPrimitive?.doubleOrNull ?: return null
            if (w <= 0 || h <= 0) return null
            fun rect(o: JsonObject?): NormalizedRect? {
                o ?: return null
                fun n(k: String) = (o[k] as? JsonPrimitive)?.doubleOrNull
                val x = n("x") ?: return null
                val y = n("y") ?: return null
                return NormalizedRect(x / w, y / h, (n("width") ?: 0.0) / w, (n("height") ?: 0.0) / h)
            }
            val boxes = (raw["boxes"] as? JsonArray).orEmpty().mapNotNull { e ->
                val b = e.jsonObject
                LayoutBox(b["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null, rect(b["frame"] as? JsonObject) ?: return@mapNotNull null, b["depth"]?.jsonPrimitive?.intOrNull ?: 0)
            }
            val focus = (raw["focus"] as? JsonObject)?.let { f ->
                fun edges(key: String): Edges {
                    val o = f[key] as? JsonObject
                    fun side(s: String) = (o?.get(s) as? JsonPrimitive)?.doubleOrNull
                    return Edges(side("top"), side("right"), side("bottom"), side("left"))
                }
                val frame = f["frame"] as? JsonObject ?: return@let null
                val flex = (f["flex"] as? JsonObject)?.let { x ->
                    fun s(k: String) = x[k].str().orEmpty()
                    fun d(k: String) = (x[k] as? JsonPrimitive)?.doubleOrNull
                    FlexLayout(s("direction"), s("justify"), s("align"), s("wrap"), d("gap"), d("rowGap"), d("columnGap"))
                }
                BoxModel(
                    id = f["id"]?.jsonPrimitive?.intOrNull ?: return@let null,
                    name = f["name"].str().orEmpty(),
                    element = f["element"].str().orEmpty(),
                    frame = rect(frame) ?: return@let null,
                    width = frame["width"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    height = frame["height"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    margin = edges("margin"),
                    padding = edges("padding"),
                    border = edges("border"),
                    flex = flex,
                    children = (f["children"] as? JsonArray).orEmpty().mapNotNull { rect(it as? JsonObject) },
                    rootWidth = w,
                    rootHeight = h,
                )
            }
            return LayoutOverlay(boxes, focus)
        }
    }
}
