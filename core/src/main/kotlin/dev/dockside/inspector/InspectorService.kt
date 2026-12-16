package dev.dockside.inspector

import java.io.File

import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.TouchPoint
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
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

/** [native]: what is under the point is native UI drawn over the app; its first component is that element. */
data class Inspection(val highlight: NormalizedRect?, val components: List<InspectedComponent>, val native: Boolean = false) {
    /** The component to open: the closest user component with a known location. */
    val primary: InspectedComponent?
        get() = components.firstOrNull { !it.host && it.location != null } ?: components.firstOrNull { it.location != null }
}

/** Finds the React component under a point of the device screen and its source location. */
class InspectorService(private val ctx: DocksideContext) {
    /** Inspect mode of the device panel: the pointer inspects components instead of touching the device. */
    val mode = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** An element to outline on the device panel while in inspect mode (an agent's rn_inspect_at). */
    val shown = kotlinx.coroutines.flow.MutableStateFlow<NormalizedRect?>(null)

    fun setMode(on: Boolean) {
        if (!on) shown.value = null
        mode.value = on
    }

    /**
     * The components under [point]. Native UI drawn over the app (an alert, an action sheet, a native
     * menu, navigation chrome) has no React view: the native accessibility tree finds it, and the
     * inspection then names it and what opened it, not the React screen behind it. While an alert or a
     * native menu is up it alone is inspected, as VoiceOver reads it alone. Sheets drawn by another
     * process (share sheet, Apple Pay) are not placed: iOS reports their elements in their own frame.
     * [nativeMaxAgeMillis] bounds how old the native tree may be (hovering reuses a recent one).
     */
    suspend fun inspectAt(point: TouchPoint, nativeMaxAgeMillis: Long = 300): Inspection? {
        val bridge = RuntimeBridge.getInstance(ctx)
        val raw = bridge.callAsync("inspectAt", buildJsonObject { put("x", point.x); put("y", point.y) })
            as? JsonObject
        val react = raw?.let { parse(it, bridge) }
        val native = nativeElements(nativeMaxAgeMillis)?.takeIf { it.isNotEmpty() } ?: return react
        val hit = NativeOverlay.elementAt(native, point)
        val menu = NativeOverlay.openMenu(native)
        // The React view found lies within the native element: the runtime checks it says the element's label
        // (a text behind a translucent native tab lies within the tab too).
        val inside = if (hit != null && react?.highlight != null && NativeOverlay.inside(react.highlight, hit.frame)) {
            react.components.firstOrNull { it.host && it.id != null }?.id
        } else null
        val answer = runCatching {
            bridge.callAsync("nativeAt", buildJsonObject {
                put("labels", JsonArray(native.map { kotlinx.serialization.json.JsonPrimitive(it.label) }))
                menu?.let { bounds ->
                    val backdrop = NativeOverlay.backdrop(native)!!
                    put("menu", buildJsonObject {
                        put("x", bounds.x); put("y", bounds.y); put("width", bounds.width); put("height", bounds.height)
                        put("backdrop", buildJsonObject {
                            put("x", backdrop.frame.x); put("y", backdrop.frame.y); put("width", backdrop.frame.width); put("height", backdrop.frame.height)
                            put("label", backdrop.label)
                        })
                    })
                }
                if (hit != null) put("element", buildJsonObject {
                    put("x", hit.frame.x); put("y", hit.frame.y); put("width", hit.frame.width); put("height", hit.frame.height)
                    put("label", hit.label)
                })
                inside?.let { put("inside", it) }
            }, timeoutMillis = 3_000) as? JsonObject
        }.getOrNull() ?: return react
        val modal = answer["modal"]?.jsonPrimitive?.boolean == true
        // A React sheet's backdrop, not a native menu: whatever is under the pointer is judged as usual.
        val menuOpen = modal && menu != null && answer["menu"]?.jsonPrimitive?.boolean != false
        if (!modal && (hit == null || answer["react"]?.jsonPrimitive?.boolean == true)) return react
        val presenters = (answer["items"] as? JsonArray).orEmpty().map { it.jsonObject }.map { item ->
            InspectedComponent(
                item["name"].str() ?: "Anonymous",
                item["host"]?.jsonPrimitive?.boolean ?: false,
                location(item, bridge),
                item["id"]?.jsonPrimitive?.content?.toIntOrNull(),
            )
        }
        // While a modal is up, it alone is inspected: outside its elements, the modal as a whole.
        if (hit == null) {
            val whole = (if (menuOpen) menu else null) ?: NativeOverlay.bounds(native) ?: return react
            val name = if (menuOpen) "Native menu" else "Native alert"
            return Inspection(whole, listOf(InspectedComponent(name, host = true, location = null)) + presenters, native = true)
        }
        return Inspection(hit.frame, listOf(NativeOverlay.describe(hit)) + presenters, native = true)
    }

    private val nativeLock = kotlinx.coroutines.sync.Mutex()

    /** The last native tree read: of which device, when. */
    private data class NativeRead(val deviceId: String, val at: Long, val elements: List<dev.dockside.a11y.NativeElement>?)
    private var nativeRead: NativeRead? = null

    /** The native tree of the selected device, read again when older than [maxAgeMillis]. */
    private suspend fun nativeElements(maxAgeMillis: Long): List<dev.dockside.a11y.NativeElement>? = nativeLock.withLock {
        val devices = dev.dockside.device.DeviceManager.getInstance(ctx)
        val device = devices.selected.value ?: return@withLock null
        // iOS only for now: Android's dump takes about a second, too slow while hovering, and is untested here.
        if (device.platform != dev.dockside.device.DevicePlatform.IOS) return@withLock null
        val now = System.currentTimeMillis()
        nativeRead?.let { if (it.deviceId == device.id && now - it.at <= maxAgeMillis) return@withLock it.elements }
        val elements = withContext(Dispatchers.IO) {
            runCatching { kotlinx.coroutines.withTimeoutOrNull(5_000) { dev.dockside.a11y.NativeAccessibility.read(device, null) } }.getOrNull()
        }
        // Another device was selected while reading: this tree is not the screen's.
        if (devices.selected.value?.id != device.id) return@withLock null
        nativeRead = NativeRead(device.id, System.currentTimeMillis(), elements)
        elements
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
    suspend fun location(item: JsonObject, bridge: RuntimeBridge = RuntimeBridge.getInstance(ctx)): StackFrame? {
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
        if (!File(location.file).isFile) return false
        // Opening the code moves the editor's cursor: that is not the user choosing another element.
        ElementLocator.getInstance(ctx).ignoreNextNavigation()
        ctx.editors.openAtLine(location.file, (location.line - 1).coerceAtLeast(0), location.column.coerceAtLeast(0))
        return true
    }

    private fun JsonElement.number(): Double = jsonPrimitive.double

    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()

    companion object : ServiceKey<InspectorService>(::InspectorService) {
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
