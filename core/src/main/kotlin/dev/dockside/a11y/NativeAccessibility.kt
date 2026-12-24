package dev.dockside.a11y

import dev.dockside.cdp.CdpClient
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.device.android.Adb
import dev.dockside.device.ios.SimHelper
import dev.dockside.inspector.NormalizedRect
import dev.dockside.util.Cli
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/** An element the platform's accessibility API exposes (what VoiceOver / TalkBack actually see). */
data class NativeElement(
    val role: String,
    val label: String,
    val value: String,
    /** As fractions of the screen. */
    val frame: NormalizedRect,
    /** Size in points (iOS) or dp (Android). */
    val widthPt: Double,
    val heightPt: Double,
    val interactive: Boolean,
    val selected: Boolean,
    /** Android: whether keyboard, D-pad and Switch Access focus can land on it (null: not known). */
    val focusable: Boolean? = null,
    /** The app's own name for it (React Native's testID), when it has one. */
    val identifier: String = "",
    val enabled: Boolean = true,
    /** A LogBox notification lies over its middle, and takes a tap there. */
    val covered: Boolean = false,
)

/** What a read of the screen gave. [dialog]: whether the window in front is smaller than the screen, null where the platform does not tell (iOS). */
class NativeScreen(val elements: List<NativeElement>, val dialog: Boolean?)

enum class NativeStatus(val text: String) {
    /** Also in Dockside's React model. */
    MATCHED("In the React model"),

    /** Only the platform exposes it: a native view (tab bar, navigation header) or a difference in models. */
    NATIVE_ONLY("Native only"),
}

/** The native tree compared with Dockside's model of the screen reader. */
data class NativeComparison(
    val elements: List<Pair<NativeElement, NativeStatus>>,
    /** Stops in the React model that the platform does not expose. */
    val notExposed: List<FocusStop>,
    val issues: List<A11yIssue>,
)

/** Reads what iOS and Android actually expose, and compares it with the React model. */
object NativeAccessibility {
    private val IOS_INTERACTIVE = setOf(
        "AXButton", "AXRadioButton", "AXCheckBox", "AXLink", "AXTextField", "AXTextArea", "AXSecureTextField",
        "AXSlider", "AXPopUpButton", "AXMenuButton", "AXSwitch", "AXIncrementor", "AXComboBox", "AXSearchField",
    )
    private val CONTAINERS = setOf("AXApplication", "AXWindow", "AXScrollArea", "AXLayoutArea", "AXSplitGroup")

    /** React Native's LogBox notifications are development tools, not part of the app. */
    private fun isDevOverlay(label: String) = label.startsWith("!, ")

    /** The sim-helper `--accessibility` output. [overlays]: with LogBox notifications, see [withDevOverlays]. */
    fun parseIos(json: String, overlays: Boolean = false): List<NativeElement> {
        val elements = CdpClient.json.parseToJsonElement(json).jsonObject["elements"]?.jsonArray ?: return emptyList()
        val items = elements.map { it.jsonObject }
        val app = items.firstOrNull { it.str("role") == "AXApplication" }?.frame() ?: return emptyList()
        val (sw, sh) = app.width to app.height
        if (sw <= 0 || sh <= 0) return emptyList()
        val out = mutableListOf<NativeElement>()
        for ((i, item) in items.withIndex()) {
            val role = item.str("role")
            val label = item.str("label").replace(' ', ' ')
            val depth = item["depth"]?.jsonPrimitive?.int ?: 0
            val hasChildren = items.getOrNull(i + 1)?.let { (it["depth"]?.jsonPrimitive?.int ?: 0) > depth } == true
            if (role in CONTAINERS || (role == "AXGroup" && hasChildren)) continue
            val f = item.frame()
            out += NativeElement(
                role = item.str("roleDescription").ifBlank { role.removePrefix("AX") },
                label = label,
                value = item.str("value"),
                frame = NormalizedRect((f.x - app.x) / sw, (f.y - app.y) / sh, f.width / sw, f.height / sh),
                widthPt = f.width,
                heightPt = f.height,
                interactive = role in IOS_INTERACTIVE,
                selected = (role == "AXRadioButton" && item.str("value") == "1") || item["selected"]?.jsonPrimitive?.booleanOrNull == true,
                identifier = item.str("identifier"),
                enabled = item["enabled"]?.jsonPrimitive?.booleanOrNull != false,
            )
        }
        return if (overlays) withDevOverlays(out) else withoutDevOverlays(out)
    }

    private data class Box(val x: Double, val y: Double, val width: Double, val height: Double)

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content.orEmpty()

    private fun JsonObject.frame(): Box {
        val f = this["frame"]?.jsonObject
        fun d(k: String) = f?.get(k)?.jsonPrimitive?.double ?: 0.0
        return Box(d("x"), d("y"), d("width"), d("height"))
    }

    private val NODE = Regex("<node ([^>]*?)/?>")
    private val ATTRIBUTE = Regex("([\\w-]+)=\"(.*?)\"")
    private val BOUNDS = Regex("\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]")

    /** One Android accessibility node, from Dockside's dumper or from `uiautomator dump`. */
    private data class AndroidNode(
        val className: String,
        val text: String,
        val description: String,
        val bounds: Box,
        val clickable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val heading: Boolean,
        val important: Boolean,
        val focusable: Boolean? = null,
        val enabled: Boolean = true,
        val resourceId: String = "",
    )

    /** A `uiautomator dump --compressed` (nodes important for accessibility), with the screen density. */
    fun parseAndroid(xml: String, density: Int, overlays: Boolean = false, display: Pair<Int, Int>? = null): List<NativeElement> {
        val nodes = NODE.findAll(xml).mapNotNull { m ->
            val a = ATTRIBUTE.findAll(m.groupValues[1]).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
            AndroidNode(
                a["class"].orEmpty(), a["text"].orEmpty(), a["content-desc"].orEmpty(), bounds(a["bounds"] ?: return@mapNotNull null) ?: return@mapNotNull null,
                clickable = a["clickable"] == "true" || a["long-clickable"] == "true", checkable = a["checkable"] == "true",
                checked = a["checked"] == "true", selected = a["selected"] == "true", heading = false, important = true,
                focusable = a["focusable"]?.let { it == "true" }, enabled = a["enabled"] != "false",
                resourceId = a["resource-id"].orEmpty(),
            )
        }.toList()
        return fromAndroidNodes(nodes, density, overlays, display)
    }

    /** The output of Dockside's Android dumper (`android-helper`, run with app_process). */
    fun parseAndroidJson(json: String, overlays: Boolean = false): List<NativeElement> {
        val root = CdpClient.json.parseToJsonElement(json).jsonObject
        val density = root["density"]?.jsonPrimitive?.int ?: 160
        fun JsonObject.flag(k: String) = this[k]?.jsonPrimitive?.boolean == true
        val nodes = root["nodes"]?.jsonArray.orEmpty().mapNotNull { element ->
            val n = element.jsonObject
            val b = n["bounds"]?.jsonArray?.map { it.jsonPrimitive.int } ?: return@mapNotNull null
            AndroidNode(
                n.str("class"), n.str("text"), n.str("contentDescription"),
                Box(b[0].toDouble(), b[1].toDouble(), (b[2] - b[0]).toDouble(), (b[3] - b[1]).toDouble()),
                clickable = n.flag("clickable") || n.flag("longClickable"), checkable = n.flag("checkable"),
                checked = n.flag("checked"), selected = n.flag("selected"), heading = n.flag("heading"),
                important = n.flag("important") || n.flag("clickable") || n.flag("focusable") || n.flag("screenReaderFocusable"),
                // The dumper writes true flags only.
                focusable = n.flag("focusable"), enabled = n.flag("enabled"), resourceId = n.str("resourceId"),
            )
        }
        fun size(k: String) = root[k]?.jsonPrimitive?.int?.takeIf { it > 0 }
        return fromAndroidNodes(nodes, density, overlays, size("width")?.let { w -> size("height")?.let { h -> w to h } })
    }

    /** [display]: its size in pixels. The first node is the active window, which is smaller when it is a dialog. */
    private fun fromAndroidNodes(nodes: List<AndroidNode>, density: Int, overlays: Boolean, display: Pair<Int, Int>?): List<NativeElement> {
        val scale = density / 160.0
        val window = nodes.firstOrNull()?.bounds ?: return emptyList()
        val screen = display?.let { (w, h) -> Box(0.0, 0.0, w.toDouble(), h.toDouble()) } ?: window
        val (sw, sh) = screen.width to screen.height
        if (sw <= 0 || sh <= 0) return emptyList()
        val parsed = nodes.drop(1).mapNotNull { n ->
            if (!n.important) return@mapNotNull null
            val b = n.bounds
            val label = n.description.ifBlank { n.text }
            val clickable = n.clickable || n.checkable
            val selected = n.selected || n.checked
            // TalkBack focuses actionable nodes and nodes with text; plain layouts are skipped.
            if (label.isBlank() && !clickable && !selected) return@mapNotNull null
            NativeElement(
                role = if (n.heading) "Heading" else n.className.substringAfterLast('.'),
                label = label,
                value = if (n.checkable) (if (n.checked) "checked" else "not checked") else "",
                frame = NormalizedRect((b.x - screen.x) / sw, (b.y - screen.y) / sh, b.width / sw, b.height / sh),
                widthPt = b.width / scale,
                heightPt = b.height / scale,
                interactive = (clickable && n.enabled) || (selected && n.className.contains("Layout")),
                selected = selected,
                focusable = n.focusable,
                // React Native's testID is the whole resource id; a native view's follows its package.
                identifier = n.resourceId.substringAfter(":id/"),
                enabled = n.enabled,
            )
        }
        // Text inside an actionable element with a name is read as part of it (TalkBack groups it).
        val grouped = parsed.filter { el ->
            !el.interactive && parsed.any { other -> other !== el && other.interactive && other.label.isNotBlank() && contains(other.frame, center(el.frame)) }
        }.toSet()
        return parsed.filter { it !in grouped }.let { if (overlays) withDevOverlays(it) else withoutDevOverlays(it) }
    }

    private fun bounds(text: String): Box? {
        val m = BOUNDS.find(text) ?: return null
        val (x1, y1, x2, y2) = m.destructured
        return Box(x1.toDouble(), y1.toDouble(), x2.toDouble() - x1.toDouble(), y2.toDouble() - y1.toDouble())
    }

    private fun unescape(s: String) = s.replace("&#10;", "\n").replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    private fun center(r: NormalizedRect) = (r.x + r.width / 2) to (r.y + r.height / 2)

    private fun contains(r: NormalizedRect, p: Pair<Double, Double>) =
        p.first >= r.x && p.first <= r.x + r.width && p.second >= r.y && p.second <= r.y + r.height

    /** Drops LogBox notifications and what lies wholly inside them (a toast can overlap a tab bar). */
    private fun withoutDevOverlays(elements: List<NativeElement>): List<NativeElement> {
        val overlays = elements.filter { isDevOverlay(it.label) }.map { it.frame }
        fun inside(r: NormalizedRect, o: NormalizedRect) =
            r.x >= o.x - 1e-3 && r.y >= o.y - 1e-3 && r.x + r.width <= o.x + o.width + 1e-3 && r.y + r.height <= o.y + o.height + 1e-3
        return elements.filter { el -> !isDevOverlay(el.label) && overlays.none { inside(el.frame, it) } }
    }

    /** Keeps LogBox notifications, which take the taps, without what lies wholly under them; what they partly cover is marked. */
    private fun withDevOverlays(elements: List<NativeElement>): List<NativeElement> {
        val overlays = elements.filter { isDevOverlay(it.label) }
        if (overlays.isEmpty()) return elements
        val visible = withoutDevOverlays(elements).toSet()
        return elements.filter { it in overlays || it in visible }
            .map { if (it !in overlays && overlays.any { o -> contains(o.frame, center(it.frame)) }) it.copy(covered = true) else it }
    }

    private fun overlap(a: NormalizedRect, b: NormalizedRect): Double {
        val w = minOf(a.x + a.width, b.x + b.width) - maxOf(a.x, b.x)
        val h = minOf(a.y + a.height, b.y + b.height) - maxOf(a.y, b.y)
        if (w <= 0 || h <= 0) return 0.0
        val inter = w * h
        return inter / (a.width * a.height + b.width * b.height - inter)
    }

    /** Whether a native element and a React stop are the same thing on screen. */
    private fun same(n: NativeElement, s: FocusStop): Boolean {
        val f = s.frame ?: return false
        return overlap(n.frame, f) >= 0.4 || (contains(f, center(n.frame)) && contains(n.frame, center(f)))
    }

    fun compare(native: List<NativeElement>, focus: List<FocusStop>, platform: DevicePlatform): NativeComparison {
        val statuses = native.map { n -> n to if (focus.any { same(n, it) }) NativeStatus.MATCHED else NativeStatus.NATIVE_ONLY }
        val notExposed = focus.filter { s -> s.frame != null && native.none { same(it, s) } }
        val issues = mutableListOf<A11yIssue>()
        val reader = if (platform == DevicePlatform.ANDROID) "TalkBack" else "VoiceOver"
        val unit = if (platform == DevicePlatform.ANDROID) "dp" else "pt"
        for ((n, status) in statuses) {
            // Keyboards, D-pads and Switch Access (in its default point-and-scan off mode) move between
            // focusable views: a clickable view that is not focusable is reached by touch only.
            if (platform == DevicePlatform.ANDROID && n.interactive && n.focusable == false) {
                issues += nativeIssue(n, "keyboard-unreachable", IssueSeverity.ERROR,
                    "${n.label.ifBlank { "This " + n.role.lowercase() }.let { if (n.label.isBlank()) it else "\"$it\"" }} can be tapped but is not focusable: a keyboard, D-pad or Switch Access cannot reach it. Do not set focusable={false} or tabIndex={-1} on it (for native views, make them focusable).")
            }
            if (status != NativeStatus.NATIVE_ONLY || !n.interactive) continue
            if (n.label.isBlank()) {
                issues += nativeIssue(n, "native-missing-label", IssueSeverity.ERROR,
                    "A native ${n.role.lowercase()} has no accessible name: $reader announces only its role. Give it a label (for navigation and tab bar items, the title or tabBarAccessibilityLabel option).")
            }
            if (n.widthPt < 24 || n.heightPt < 24) {
                issues += nativeIssue(n, "target-size", IssueSeverity.WARNING,
                    "Native ${n.role.lowercase()} \"${n.label}\" is ${n.widthPt.toInt()}×${n.heightPt.toInt()} $unit; at least 24×24 is needed.")
            }
        }
        return NativeComparison(statuses, notExposed, issues)
    }

    private fun nativeIssue(n: NativeElement, rule: String, severity: IssueSeverity, message: String) =
        A11yIssue(rule, severity, message, id = 0, owners = emptyList(), element = "Native ${n.role}", frame = n.frame, site = null)

    /** Reads the native tree of the device's frontmost app; null when it cannot be read. */
    suspend fun read(device: DeviceDescriptor, adb: Adb?, overlays: Boolean = false): List<NativeElement>? = readScreen(device, adb, overlays)?.elements

    /** Whether the window that Dockside's Android dumper read is a dialog: smaller than the display both ways. Null when it does not say. */
    fun isDialog(json: String): Boolean? {
        val root = CdpClient.json.parseToJsonElement(json).jsonObject
        fun size(k: String) = root[k]?.jsonPrimitive?.int?.takeIf { it > 0 }
        val b = root["nodes"]?.jsonArray?.firstOrNull()?.jsonObject?.get("bounds")?.jsonArray?.map { it.jsonPrimitive.int } ?: return null
        return b[2] - b[0] < (size("width") ?: return null) && b[3] - b[1] < (size("height") ?: return null)
    }

    /** The same of a `uiautomator dump`, on a [display] of that size: its first node is the window too. */
    internal fun isDialog(xml: String, display: Pair<Int, Int>?): Boolean? {
        val (width, height) = display ?: return null
        val (left, top, right, bottom) = Regex("<node [^>]*?bounds=\"\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]\"").find(xml)?.destructured ?: return null
        return right.toInt() - left.toInt() < width && bottom.toInt() - top.toInt() < height
    }

    /** [read], and whether a dialog is in front. */
    suspend fun readScreen(device: DeviceDescriptor, adb: Adb?, overlays: Boolean = false): NativeScreen? = when (device.platform) {
        DevicePlatform.IOS -> {
            val helper = SimHelper.locate()
            if (helper == null) {
                null
            } else {
                val result = Cli.run(listOf(helper.path, "--udid", device.id, "--accessibility"), timeout = 30.seconds)
                if (result.exitCode == 0) NativeScreen(parseIos(result.stdout, overlays), dialog = null) else null
            }
        }
        DevicePlatform.ANDROID -> if (adb == null) null else readAndroid(adb, overlays)
    }

    private const val DUMPER = "/data/local/tmp/dockside-a11y.jar"

    /**
     * Dockside's dumper reads the tree without waiting for the screen to be idle; `uiautomator dump`
     * (the fallback) gives up while anything animates.
     */
    /** Puts Dockside's dumper on the device (when missing or changed). False when the plugin has none. */
    suspend fun ensureDumper(adb: Adb): Boolean {
        val jar = NativeAccessibility::class.java.getResourceAsStream("/android/dockside-a11y.jar")?.use { it.readBytes() } ?: return false
        val local = java.io.File(System.getProperty("java.io.tmpdir"), "dockside-a11y-${jar.contentHashCode().toUInt()}.jar")
        if (!local.isFile) local.writeBytes(jar)
        val size = adb.shell("stat", "-c", "%s", DUMPER).stdout.trim().toIntOrNull()
        if (size != jar.size) adb.run("push", local.path, DUMPER, timeout = 30.seconds)
        return true
    }

    /** The node a screen reader has focused (TalkBack's green outline): its JSON, or null. */
    suspend fun androidFocus(adb: Adb): JsonObject? {
        if (!ensureDumper(adb)) return null
        val result = dump(adb, "focus")
        val json = result.stdout.lineSequence().firstOrNull { it.startsWith("{") } ?: return null
        return runCatching { CdpClient.json.parseToJsonElement(json).jsonObject["nodes"]?.jsonArray?.firstOrNull()?.jsonObject }.getOrNull()
    }

    /**
     * Android gives one program at a time the connection that reads the screen. Dockside takes it for the moment of a
     * read, so another one of its reads is over soon; Argent's helper keeps it while it runs, and is started again by
     * Argent when it needs it, so it is stopped. A test that runs is not: see [holder].
     */
    private suspend fun dump(adb: Adb, vararg args: String): Cli.Result {
        suspend fun once() = adb.shell("CLASSPATH=$DUMPER", "app_process", "/system/bin", "dev.dockside.a11y.Dump", *args, timeout = 30.seconds)
        var result = once()
        for (attempt in 1..3) {
            if (!refused(result)) break
            makeRoom(adb)
            delay(150)
            result = once()
        }
        return result
    }

    /** Stops Argent's helper if it keeps the connection. */
    suspend fun makeRoom(adb: Adb) {
        if (holder(adb) == ARGENT) adb.shell("am", "force-stop", ARGENT, timeout = 10.seconds)
    }

    /** The reader ends itself like this when another program has the connection. */
    private fun refused(result: Cli.Result) = result.exitCode == 137 && !result.stdout.contains('{')

    private const val ARGENT = "com.argent.androiddevtools"

    /** The package of the test or tool that runs on the device and keeps the connection, or null when there is none. */
    suspend fun holder(adb: Adb): String? = holder(adb.shell("ps", "-A", "-o", "ARGS", timeout = 10.seconds).stdout)

    /** `… com.android.commands.am.Am instrument -w -e debug false com.example.test/androidx.test.runner.AndroidJUnitRunner` */
    internal fun holder(processes: String): String? = processes.lineSequence().firstOrNull { " instrument " in it && ("commands.am.Am" in it || it.trimStart().startsWith("am ") || "cmd activity" in it) }
        ?.trim()?.split(Regex("\\s+"))?.lastOrNull { '/' in it && !it.startsWith("/") && !it.startsWith("app_process") }?.substringBefore('/')

    private suspend fun readAndroid(adb: Adb, overlays: Boolean): NativeScreen? {
        if (ensureDumper(adb)) {
            val result = dump(adb)
            val json = result.stdout.lineSequence().firstOrNull { it.startsWith("{") }
            if (json != null) return runCatching { NativeScreen(parseAndroidJson(json, overlays), isDialog(json)) }.getOrNull()
            // uiautomator needs the same connection.
            if (refused(result)) return null
        }
        val path = "/data/local/tmp/dockside-accessibility.xml"
        adb.shell("rm", "-f", path)
        val dump = adb.shell("uiautomator", "dump", "--compressed", path, timeout = 30.seconds)
        if ("dumped to" !in dump.stdout) return null
        val xml = adb.shell("cat", path).stdout
        val density = Regex("(\\d+)").findAll(adb.shell("wm", "density").stdout).lastOrNull()?.value?.toIntOrNull() ?: 160
        val display = displaySize(adb.shell("wm", "size").stdout, xml)
        return if ("<node" in xml) NativeScreen(parseAndroid(xml, density, overlays, display), isDialog(xml, display)) else null
    }

    /** From `wm size`, whose last line is the size in use, for the way the device was turned when [xml] was dumped. */
    internal fun displaySize(wmSize: String, xml: String): Pair<Int, Int>? {
        val (w, h) = Regex("(\\d+)x(\\d+)").findAll(wmSize).lastOrNull()?.destructured?.let { (w, h) -> w.toInt() to h.toInt() } ?: return null
        val turned = Regex("rotation=\"(\\d)\"").find(xml)?.groupValues?.get(1)?.toInt()?.let { it % 2 == 1 } == true
        return if (turned) h to w else w to h
    }
}
