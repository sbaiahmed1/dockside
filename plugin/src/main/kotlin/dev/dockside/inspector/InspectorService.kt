package dev.dockside.inspector

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.device.TouchPoint
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A rectangle as fractions (0..1) of the app's root view. */
data class NormalizedRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    /** Whether the two share at least half of the smaller one's area. */
    fun overlaps(other: NormalizedRect): Boolean {
        val w = minOf(x + width, other.x + other.width) - maxOf(x, other.x)
        val h = minOf(y + height, other.y + other.height) - maxOf(y, other.y)
        if (w <= 0 || h <= 0) return false
        return w * h >= 0.5 * minOf(width * height, other.width * other.height)
    }
}

data class InspectedComponent(val name: String, val host: Boolean, val location: StackFrame?, val id: Int? = null)

data class Inspection(val highlight: NormalizedRect?, val components: List<InspectedComponent>) {
    /** The component to open: the closest user component with a known location. */
    val primary: InspectedComponent?
        get() = components.firstOrNull { !it.host && it.location != null } ?: components.firstOrNull { it.location != null }
}

/** Finds the React component under a point of the device screen and its source location. */
@Service(Service.Level.PROJECT)
class InspectorService(private val project: Project) {
    /** Inspect mode of the device panel: the pointer inspects components instead of touching the device. */
    val mode = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** An element to outline on the device panel while in inspect mode (an agent's rn_inspect_at). */
    val shown = kotlinx.coroutines.flow.MutableStateFlow<NormalizedRect?>(null)

    fun setMode(on: Boolean) {
        if (!on) shown.value = null
        mode.value = on
    }

    suspend fun inspectAt(point: TouchPoint): Inspection? {
        val bridge = RuntimeBridge.getInstance(project)
        val raw = bridge.callAsync("inspectAt", buildJsonObject { put("x", point.x); put("y", point.y) })
            as? JsonObject ?: return null
        return parse(raw, bridge)
    }

    private suspend fun parse(raw: JsonObject, bridge: RuntimeBridge): Inspection {
        val root = raw["root"] as? JsonObject
        val rootW = root?.get("width")?.number() ?: 0.0
        val rootH = root?.get("height")?.number() ?: 0.0
        val frame = raw["frame"] as? JsonObject
        val highlight = if (frame != null && rootW > 0 && rootH > 0) {
            NormalizedRect(
                frame["x"]!!.number() / rootW, frame["y"]!!.number() / rootH,
                frame["width"]!!.number() / rootW, frame["height"]!!.number() / rootH,
            )
        } else null
        val items = (raw["items"] as? JsonArray).orEmpty().map { it.jsonObject }
        val components = items.map { item ->
            InspectedComponent(
                item["name"].str() ?: "Anonymous",
                item["host"]?.jsonPrimitive?.boolean ?: false,
                location(item, bridge),
                item["id"]?.jsonPrimitive?.content?.toIntOrNull(),
            )
        }
        return Inspection(highlight, components)
    }

    /**
     * Where a component was created, in project source: the JSX source location (React 18) or the
     * creation stack (React 19), mapped through the bundler's source maps.
     */
    suspend fun location(item: JsonObject, bridge: RuntimeBridge = RuntimeBridge.getInstance(project)): StackFrame? {
        val source = item["source"] as? JsonObject
        if (source != null) {
            return StackFrame(item["name"].str().orEmpty(), source["file"].str().orEmpty(), source["line"]!!.jsonPrimitive.int, source["column"]?.jsonPrimitive?.int ?: 0)
        }
        val frames = StackParsing.parse(item["stack"].str().orEmpty())
        val symbolicator = bridge.symbolicator
        val mapped = if (symbolicator != null && frames.isNotEmpty()) symbolicator.symbolicate(frames) else frames
        return mapped.firstOrNull { it.isProjectSource }
    }

    suspend fun open(component: InspectedComponent): Boolean {
        val location = component.location ?: return false
        val file = LocalFileSystem.getInstance().refreshAndFindFileByPath(location.file) ?: return false
        // Opening the code moves the editor's cursor: that is not the user choosing another element.
        ElementLocator.getInstance(project).ignoreNextNavigation()
        withContext(Dispatchers.EDT) {
            OpenFileDescriptor(project, file, (location.line - 1).coerceAtLeast(0), location.column.coerceAtLeast(0)).navigate(true)
        }
        return true
    }

    private fun JsonElement.number(): Double = jsonPrimitive.double

    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()

    companion object {
        fun getInstance(project: Project): InspectorService = project.service()
    }
}

/** Parses JavaScript `Error.stack` strings (Hermes and V8 formats). */
object StackParsing {
    private val frame = Regex("""(?:at\s+)?([^\s(@]*)\s*[(@]?((?:https?|file)://[^\s)]+?):(\d+):(\d+)\)?""")

    fun parse(stack: String): List<StackFrame> = stack.lineSequence().mapNotNull { line ->
        val match = frame.find(line) ?: return@mapNotNull null
        val (name, url, lineNumber, column) = match.destructured
        StackFrame(name.ifEmpty { "<anonymous>" }, url, lineNumber.toInt(), column.toInt())
    }.toList()
}
