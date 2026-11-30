package dev.dockside.a11y

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.inspector.NormalizedRect
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

enum class IssueSeverity { ERROR, WARNING, INFO }

/**
 * Where a rule comes from. EN 301 549 is the EU's harmonised accessibility standard (European
 * Accessibility Act, Web Accessibility Directive; national references such as RAAM build on it).
 * V3.2.1 (WCAG 2.1 AA) is the version cited in the Official Journal; V4.1.1 (WCAG 2.2 AA,
 * September 2026) numbers some clauses without the "open functionality" suffix.
 */
data class StandardReference(val enV3: String?, val enV4: String?, val wcag: String?, val title: String) {
    val short: String
        get() = listOfNotNull((enV3 ?: enV4)?.let { "EN $it" }, wcag?.let { "WCAG $it" }).joinToString(" · ")
            .ifEmpty { if ("touch targets" in title) "Platform guideline" else "Best practice" }

    val description: String
        get() = buildString {
            append(title)
            if (enV3 != null) append("\nEN 301 549 V3.2.1: clause $enV3") else append("\nEN 301 549 V3.2.1: no requirement")
            if (enV4 != null) append("\nEN 301 549 V4.1.1: clause $enV4")
            if (wcag != null) append("\nWCAG success criterion $wcag")
        }

    companion object {
        private val NAME_ROLE_VALUE = StandardReference("11.4.1.2.1", "11.4.1.2", "4.1.2", "Name, role, value")

        fun of(rule: String): StandardReference = when (rule) {
            "missing-label", "missing-role", "missing-state", "nested-interactive", "hidden-interactive" -> NAME_ROLE_VALUE
            "label-in-name" -> StandardReference("11.2.5.3.1", "11.2.5.3", "2.5.3", "Label in name")
            "image-label" -> StandardReference("11.1.1.1.1", "11.1.1.1", "1.1.1", "Non-text content")
            "low-contrast" -> StandardReference("11.1.4.3", "11.1.4.3", "1.4.3", "Contrast (minimum)")
            "non-text-contrast" -> StandardReference("11.1.4.11", "11.1.4.11", "1.4.11", "Non-text contrast")
            "no-font-scaling", "max-font-scale", "text-not-scaling", "text-truncated", "text-clipped", "text-overlap" ->
                StandardReference("11.1.4.4.1", "11.1.4.4", "1.4.4", "Resize text")
            "content-offscreen", "reflow" -> StandardReference("11.1.4.10", "11.1.4.10", "1.4.10", "Reflow")
            "heading-not-marked" -> StandardReference("11.1.3.1.1", "11.1.3.1", "1.3.1", "Info and relationships")
            "reading-order" -> StandardReference("11.1.3.2.1", "11.1.3.2", "1.3.2", "Meaningful sequence")
            "orientation-lock" -> StandardReference("11.1.3.4", "11.1.3.4", "1.3.4", "Orientation")
            "uninformative-label" -> StandardReference("11.2.4.6", "11.2.4.6", "2.4.6", "Headings and labels")
            "input-label", "placeholder-label" -> StandardReference("11.3.3.2", "11.3.3.2", "3.3.2", "Labels or instructions")
            "target-size" -> StandardReference(null, "11.2.5.8", "2.5.8 (WCAG 2.2)", "Target size (minimum)")
            "inline-link", "native-missing-label", "adjustable-no-actions" -> NAME_ROLE_VALUE
            "touch-only" -> StandardReference("11.2.1.1.1", "11.2.1.1", "2.1.1", "Keyboard")
            "gesture-only" -> StandardReference("11.2.5.1", "11.2.5.1", "2.5.1", "Pointer gestures")
            "overlay-not-modal", "focus-not-moved" -> StandardReference("11.2.4.3", "11.2.4.3", "2.4.3", "Focus order")
            "status-not-announced" -> StandardReference("11.4.1.3.1", "11.4.1.3", "4.1.3", "Status messages")
            // V3.2.1 leaves 11.2.4.2 void for software; V4.1.1 requires screens to be titled.
            "screen-title" -> StandardReference(null, "11.2.4.2", "2.4.2", "Non-web software titled")
            "input-purpose" -> StandardReference("11.1.3.5.1", "11.1.3.5", "1.3.5", "Identify input purpose")
            "error-colour-only", "link-colour-only" -> StandardReference("11.1.4.1", "11.1.4.1", "1.4.1", "Use of colour")
            "error-not-announced" -> StandardReference("11.3.3.1.1", "11.3.3.1", "3.3.1", "Error identification")
            "video-captions" -> StandardReference("11.1.2.2", "11.1.2.2", "1.2.2", "Captions (prerecorded)")
            "moving-content" -> StandardReference("11.2.2.2", "11.2.2.2", "2.2.2", "Pause, stop, hide")
            "keyboard-unreachable" -> StandardReference("11.2.1.1.1", "11.2.1.1", "2.1.1", "Keyboard")
            // EN 301 549 leaves 3.2.3 and 3.2.4 void for software (they are about sets of web pages).
            "inconsistent-identification" -> StandardReference(null, null, "3.2.4", "Consistent identification (void for software in EN 301 549)")
            "message-too-fast" -> StandardReference("11.2.2.1", "11.2.2.1", "2.2.1", "Timing adjustable")
            "flashing" -> StandardReference("11.2.3.1", "11.2.3.1", "2.3.1", "Three flashes or below threshold")
            // AAA, outside EN 301 549: platform guidance (Apple, Android) to honour the setting.
            "reduce-motion" -> StandardReference(null, null, "2.3.3 (AAA)", "Animation from interactions; the system's Reduce Motion setting")
            "pointer-down" -> StandardReference("11.2.5.2", "11.2.5.2", "2.5.2", "Pointer cancellation")
            "motion-actuation" -> StandardReference("11.2.5.4", "11.2.5.4", "2.5.4", "Motion actuation")
            "audio-autoplay" -> StandardReference("11.1.4.2", "11.1.4.2", "1.4.2", "Audio control")
            "text-spacing" -> StandardReference("11.1.4.12", "11.1.4.12", "1.4.12", "Text spacing")
            "rtl-not-mirrored", "rtl-icon", "talkback-order" -> StandardReference("11.1.3.2.1", "11.1.3.2", "1.3.2", "Meaningful sequence")
            "talkback-unreached" -> NAME_ROLE_VALUE
            "small-target" -> StandardReference(null, null, null, "Apple Human Interface Guidelines (44 pt) and Material Design (48 dp) touch targets")
            else -> StandardReference(null, null, null, "Screen reader best practice")
        }
    }
}

/** An accessibility problem found on the current screen (or in the app's configuration). */
data class A11yIssue(
    val rule: String,
    val severity: IssueSeverity,
    val message: String,
    /** Tree id of the native view, and the components that created it (closest first). */
    val id: Int,
    val owners: List<Pair<Int, String>>,
    val element: String,
    /** The element's frame as fractions of the screen. */
    val frame: NormalizedRect?,
    /** Where the element is created in project code, as reported by the app (resolved on demand). */
    val site: JsonObject?,
    /** For configuration issues: the file and line. */
    val file: File? = null,
    val line: Int = 0,
    /** The screen (route) it was found on, when several screens were audited. */
    val screen: String? = null,
    /**
     * The screen as it was when [frame] was measured, when that differs from the audit's screenshot
     * (found at the largest text size, in landscape, in dark mode…). Reports draw the issue on it.
     */
    val capture: java.awt.image.BufferedImage? = null,
) {
    val title: String
        get() = when (rule) {
            "missing-label" -> "Missing accessible name"
            "label-in-name" -> "Label does not match text"
            "missing-role" -> "Missing role"
            "missing-state" -> "State not announced"
            "nested-interactive" -> "Unreachable nested control"
            "hidden-interactive" -> "Control hidden from screen readers"
            "uninformative-label" -> "Uninformative label"
            "role-in-label" -> "Role repeated in label"
            "hint-repeats-label" -> "Hint repeats label"
            "duplicate-announcement" -> "Announced twice"
            "heading-not-marked" -> "Heading not announced"
            "input-label" -> "Text field without label"
            "placeholder-label" -> "Placeholder as label"
            "target-size" -> "Target too small"
            "small-target" -> "Below recommended target"
            "low-contrast" -> "Low contrast"
            "non-text-contrast" -> "Field hard to see"
            "no-font-scaling" -> "Text does not scale"
            "max-font-scale" -> "Text scaling capped"
            "image-label" -> "Image without label"
            "reading-order" -> "Reading order"
            "orientation-lock" -> "Orientation locked"
            "inline-link" -> "Link inside text not reachable"
            "touch-only" -> "Touch-only control"
            "gesture-only" -> "Gesture-only action"
            "overlay-not-modal" -> "Overlay not modal"
            "status-not-announced" -> "Change not announced"
            "screen-title" -> "Screen without title"
            "input-purpose" -> "Input purpose missing"
            "error-colour-only" -> "Error shown only by colour"
            "error-not-announced" -> "Error not announced"
            "video-captions" -> "Video without captions"
            "native-missing-label" -> "Native element without name"
            "moving-content" -> "Moving content"
            "flashing" -> "Flashing content"
            "keyboard-unreachable" -> "Keyboard cannot use it"
            "focus-not-moved" -> "Focus not moved to panel"
            "adjustable-no-actions" -> "Slider cannot be adjusted"
            "link-colour-only" -> "Link shown by colour only"
            "inconsistent-identification" -> "Named differently across screens"
            "message-too-fast" -> "Message removed too soon"
            "reduce-motion" -> "Ignores Reduce Motion"
            "pointer-down" -> "Acts on touch down"
            "motion-actuation" -> "Shake or tilt only"
            "audio-autoplay" -> "Sound plays by itself"
            "text-spacing" -> "Breaks with text spacing"
            "rtl-not-mirrored" -> "Not mirrored right-to-left"
            "rtl-icon" -> "Arrow not mirrored"
            "talkback-order" -> "TalkBack order differs"
            "talkback-unreached" -> "TalkBack cannot reach it"
            "text-not-scaling" -> "Text does not grow"
            "text-truncated" -> "Text cut off"
            "text-clipped" -> "Text clipped"
            "text-overlap" -> "Text overlaps"
            "content-offscreen" -> "Runs off screen"
            else -> rule
        }

    val component: String get() = owners.firstOrNull()?.second ?: element

    /** In landscape, clipped or overlapping content is a reflow problem rather than a text size one. */
    val reference: StandardReference
        get() = when {
            (message.startsWith(LANDSCAPE) || message.startsWith(DISPLAY_SIZE)) && rule in setOf("text-clipped", "text-overlap", "content-offscreen") -> StandardReference.of("reflow")
            message.startsWith(RIGHT_TO_LEFT) && rule in setOf("text-clipped", "text-overlap", "content-offscreen") -> StandardReference.of("rtl-not-mirrored")
            else -> StandardReference.of(rule)
        }

    companion object {
        const val LARGEST_TEXT = "At the largest text size"
        const val DARK_MODE = "In dark mode"
        const val INCREASED_CONTRAST = "With Increase Contrast on"
        const val LANDSCAPE = "In landscape"
        const val DISPLAY_SIZE = "At the largest display size"
        const val TEXT_SPACING = "With increased text spacing"
        const val RIGHT_TO_LEFT = "In right-to-left layout"
        const val TALKBACK = "With TalkBack"
    }
}

/** A stop of the screen reader: what VoiceOver or TalkBack focuses, in order, and announces. */
data class FocusStop(
    val order: Int,
    val id: Int,
    val element: String,
    val owners: List<Pair<Int, String>>,
    val frame: NormalizedRect?,
    val site: JsonObject?,
    val label: String,
    val role: String?,
    val announcement: String,
    val interactive: Boolean,
) {
    val component: String get() = owners.firstOrNull()?.second ?: element
}

/** What a screen contains: tells which criteria apply (no video, captions do not). */
data class Inventory(val texts: Int, val images: Int, val inputs: Int, val videos: Int, val interactive: Int) {
    operator fun plus(o: Inventory) = Inventory(texts + o.texts, images + o.images, inputs + o.inputs, videos + o.videos, interactive + o.interactive)
}

/** One screen of an audit of every screen: its result, or why it was not audited. */
data class ScreenAudit(val screen: String, val result: AuditResult?, val note: String? = null)

data class AuditResult(
    val issues: List<A11yIssue>,
    val checked: Int,
    val focus: List<FocusStop> = emptyList(),
    val platform: DevicePlatform = DevicePlatform.IOS,
    /** What the platform's accessibility API exposes, compared with the React model (null if unreadable). */
    val native: NativeComparison? = null,
    /** For an audit of every screen: each screen's result. */
    val screens: List<ScreenAudit> = emptyList(),
    val inventory: Inventory? = null,
    /** The device screen when it was audited (for reports). */
    val screenshot: java.awt.image.BufferedImage? = null,
    /** Whether the full audit ran: text size, dark mode, landscape and motion were checked too. */
    val full: Boolean = false,
    /** The screen a single-screen audit ran on: the route, or the preview shown. */
    val screenName: String? = null,
    /** What TalkBack landed on, in order, in the full audit's TalkBack run (Android; null when not run). */
    val talkback: List<TalkBackWalk.Step>? = null,
) {
    val screenReader: String get() = if (platform == DevicePlatform.ANDROID) "TalkBack" else "VoiceOver"
}

/**
 * Audits the screen the app shows: what VoiceOver/TalkBack focus and announce, and the defects
 * that follow (names, roles, states, unreachable controls, labels, headings, reading order),
 * plus what is seen (contrast, text scaling, target sizes), through the injected runtime; and the
 * app's configuration (orientation locks).
 */
@Service(Service.Level.PROJECT)
class AccessibilityService(private val project: Project, private val scope: CoroutineScope) {
    private val _result = MutableStateFlow<AuditResult?>(null)
    val result: StateFlow<AuditResult?> = _result.asStateFlow()

    private val _baseline = MutableStateFlow<Baseline.Saved?>(null)

    /** The saved audit later audits are compared with (`.dockside/accessibility-baseline.json`). */
    val baseline: StateFlow<Baseline.Saved?> = _baseline.asStateFlow()

    private val _comparison = MutableStateFlow<Baseline.Comparison?>(null)

    /** The last result compared with the baseline (null without one, or on other screens). */
    val comparison: StateFlow<Baseline.Comparison?> = _comparison.asStateFlow()


    private val _locations = MutableStateFlow<List<Pair<A11yIssue, StackFrame>>>(emptyList())

    /** Where in the project's code each issue of the last result is created (shown in the editor). */
    val locations: StateFlow<List<Pair<A11yIssue, StackFrame>>> = _locations.asStateFlow()

    init {
        _baseline.value = baselineFile()?.takeIf { it.isFile }?.let { Baseline.read(it) }
        scope.launch {
            result.collectLatest { r ->
                _comparison.value = r?.let { res -> _baseline.value?.let { Baseline.compare(it, res) } }
                _locations.value = if (r == null) emptyList() else runCatching { locate(r.issues) }.getOrDefault(emptyList())
                com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.getInstance(project).restart()
            }
        }
    }

    /**
     * The project source line that creates each issue's element. When that line is inside a wrapper
     * component that passes its props on (`{...props}`), the place the wrapper is used is where a
     * fix belongs: the closest owner's usage.
     */
    suspend fun locate(issues: List<A11yIssue>): List<Pair<A11yIssue, StackFrame>> {
        val inspector = InspectorService.getInstance(project)
        val tree = dev.dockside.components.ComponentTreeService.getInstance(project)
        val cache = mutableMapOf<String, StackFrame?>()
        val out = mutableListOf<Pair<A11yIssue, StackFrame>>()
        for (issue in issues.filter { it.file == null }.take(150)) {
            val site = issue.site ?: continue
            var location = cache.getOrPut(site.toString()) { runCatching { inspector.location(site) }.getOrNull() }
            if (location == null || !location.isProjectSource) continue
            if (spreadsProps(location)) {
                val usage = issue.owners.firstOrNull()?.let { (id, _) -> runCatching { tree.details(id)?.usage }.getOrNull() }
                if (usage != null && usage.isProjectSource) location = usage
            }
            out += issue to location
        }
        return out
    }

    private suspend fun spreadsProps(location: StackFrame): Boolean = com.intellij.openapi.application.readAction {
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(location.file) ?: return@readAction false
        val psi = com.intellij.psi.PsiManager.getInstance(project).findFile(file) ?: return@readAction false
        val tag = dev.dockside.a11y.editor.AuditIssueAnnotator.tagAt(psi, location.line) ?: return@readAction false
        tag.attributes.any { it.text.trim().startsWith("{...") } || Regex("\\{\\s*\\.\\.\\.").containsMatchIn(tag.text.substringBefore('>'))
    }

    private val _outlined = MutableStateFlow(false)
    /** Whether every issue is outlined on the device. */
    val outlined: StateFlow<Boolean> = _outlined.asStateFlow()

    fun setOutlined(on: Boolean) {
        _outlined.value = on
    }

    /** Runs the audit; null when the app is not connected. */
    suspend fun audit(): AuditResult? {
        val platform = DeviceManager.getInstance(project).selected.value?.platform ?: DevicePlatform.IOS
        // Apple's guidelines ask for 44×44 pt, Android's for 48×48 dp.
        val minTarget = if (platform == DevicePlatform.ANDROID) 48 else 44
        val args = buildJsonObject {
            put("minTarget", minTarget)
            put("platform", if (platform == DevicePlatform.ANDROID) "android" else "ios")
        }
        // The screen as the runtime measures it: taken right before, not after the (slow) native
        // tree read, so what moves meanwhile (scrolling, animations) does not shift the outlines.
        val frame = DeviceManager.getInstance(project).session.value?.frames?.value
        val shot = screenshot()
        val raw = runCatching { RuntimeBridge.getInstance(project).callAsync("a11yAudit", args, timeoutMillis = 60_000) }
            .getOrNull() as? JsonObject ?: return null
        val measured = frame?.let { pixelContrastIssues(raw, Screenshots.upright(it.image, it.rotation, maxWidth = Int.MAX_VALUE)) }.orEmpty()
        val parsed = parse(raw, platform).let { it.copy(issues = it.issues + measured) }
        val root = (AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project))?.root
        val config = root?.let { ConfigChecks.orientationLocks(it, platform) + ConfigChecks.motionActuation(it) }.orEmpty()
        val native = nativeComparison(parsed.focus, platform)
        // The same control found unreachable in both models is reported once (the React one, which
        // points at the code).
        val nativeIssues = native?.issues.orEmpty().filterNot { n ->
            parsed.issues.any { it.rule == n.rule && it.frame != null && n.frame != null && it.frame.overlaps(n.frame) }
        }
        return parsed.copy(screenName = currentScreen(), issues = (parsed.issues + config + nativeIssues).sortedBy { it.severity.ordinal }, native = native, screenshot = shot)
            .also { _result.value = it }
    }

    /** The route shown, or the preview (with where it is declared, as several can share a title). */
    private fun currentScreen(): String? {
        dev.dockside.preview.PreviewService.getInstance(project).open.value?.let { p ->
            return "Preview ${p.title}" + (p.location?.let { " (${java.io.File(it.file).name}:${it.line})" } ?: "")
        }
        return dev.dockside.router.RouterService.getInstance(project).current.value?.display
    }

    private fun baselineFile() = project.basePath?.let { Baseline.file(it) }

    /** Saves the last result as the baseline. */
    fun saveBaseline(): java.io.File? {
        val result = _result.value ?: return null
        val file = baselineFile() ?: return null
        val saved = Baseline.of(result, DeviceManager.getInstance(project).selected.value?.name)
        Baseline.write(saved, file)
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
        _baseline.value = saved
        _comparison.value = Baseline.compare(saved, result)
        return file
    }

    /** A copy of the device screen, upright and at most 480 px wide. */
    private fun screenshot(): java.awt.image.BufferedImage? =
        DeviceManager.getInstance(project).session.value?.frames?.value?.let { Screenshots.upright(it.image, it.rotation) }

    object Screenshots {
        /** [source] turned [quarterTurns] clockwise and scaled to at most [maxWidth] px wide. */
        fun upright(source: java.awt.image.BufferedImage, quarterTurns: Int, maxWidth: Int = 480): java.awt.image.BufferedImage {
            val turns = ((quarterTurns % 4) + 4) % 4
            val (sw, sh) = if (turns % 2 == 0) source.width to source.height else source.height to source.width
            val scale = minOf(1.0, maxWidth.toDouble() / sw)
            val w = (sw * scale).toInt().coerceAtLeast(1)
            val h = (sh * scale).toInt().coerceAtLeast(1)
            val copy = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            copy.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                translate(w / 2.0, h / 2.0)
                rotate(Math.toRadians(90.0 * turns))
                val (dw, dh) = if (turns % 2 == 0) w to h else h to w
                drawImage(source, -dw / 2, -dh / 2, dw, dh, null)
                dispose()
            }
            return copy
        }
    }

    /** What VoiceOver / TalkBack actually see (native views included), compared with the React model. */
    private suspend fun nativeComparison(focus: List<FocusStop>, platform: DevicePlatform): NativeComparison? {
        val devices = DeviceManager.getInstance(project)
        val device = devices.selected.value ?: return null
        val adb = if (device.platform == DevicePlatform.ANDROID) devices.android.adbFor(device) else null
        val native = runCatching { NativeAccessibility.read(device, adb) }
            .onFailure { com.intellij.openapi.diagnostic.Logger.getInstance(AccessibilityService::class.java).warn("Could not read the native accessibility tree", it) }
            .getOrNull()
        if (native == null) {
            com.intellij.openapi.diagnostic.Logger.getInstance(AccessibilityService::class.java).info("No native accessibility tree for ${device.name} (adb: ${adb?.serial})")
            return null
        }
        return NativeAccessibility.compare(native, focus, platform)
    }

    fun clear() {
        _result.value = null
    }

    /**
     * Opens every route of the app (Expo Router file routes, or React Navigation route names) and
     * audits each, then goes back to the screen it started from. Routes with parameters, and routes
     * the app's navigator does not show, are listed with the reason they were skipped.
     */
    suspend fun auditAllScreens(progress: (String) -> Unit = {}): AuditResult? {
        if (RuntimeBridge.getInstance(project).client == null) return null
        val router = dev.dockside.router.RouterService.getInstance(project)
        router.refresh()
        kotlinx.coroutines.delay(1000)
        val routes = router.routes.value
        val start = router.current.value?.display
        val screens = mutableListOf<ScreenAudit>()
        for ((i, route) in routes.withIndex()) {
            if ('[' in route) {
                screens += ScreenAudit(route, null, "Needs parameters: open it in the app and run the audit there.")
                continue
            }
            progress("Opening $route (${i + 1} of ${routes.size})…")
            if (!showsRoute(router, route)) {
                router.open(route)
                if (!waitForRoute(router, route)) {
                    screens += ScreenAudit(route, null, "Could not be opened directly: the app's navigator does not show it, or it is reached from another screen.")
                    continue
                }
                kotlinx.coroutines.delay(1500) // let it render
            }
            progress("Checking $route (${i + 1} of ${routes.size})…")
            screens += ScreenAudit(route, audit())
        }
        if (start != null && !showsRoute(router, start)) router.open(start)
        return combine(screens)
    }

    /**
     * One result of several audited screens: their issues (tagged with the screen), plus what only a
     * comparison of the screens shows (WCAG 3.2.4 consistent identification).
     */
    fun combine(audits: List<ScreenAudit>): AuditResult? {
        val consistency = Consistency.issues(audits.mapNotNull { s -> s.result?.let { s.screen to it.focus } })
        val screens = audits.map { s ->
            val extra = consistency[s.screen].orEmpty()
            if (s.result == null || extra.isEmpty()) s else s.copy(result = s.result.copy(issues = (s.result.issues + extra).sortedBy { it.severity.ordinal }))
        }
        val audited = screens.mapNotNull { it.result }
        if (audited.isEmpty()) return null
        // Configuration issues (app.json, manifests) are the same on every screen: listed once.
        val issues = screens.flatMap { s -> s.result?.issues.orEmpty().map { if (it.file != null) it else it.copy(screen = s.screen) } }
            .distinctBy { if (it.file != null) Triple(it.rule, it.file.path, it.line) else Triple(it.rule, it.screen, it.message + it.id) }
        val result = AuditResult(
            issues = issues.sortedBy { it.severity.ordinal },
            checked = audited.sumOf { it.checked },
            platform = audited.first().platform,
            screens = screens,
            inventory = audited.mapNotNull { it.inventory }.reduceOrNull(Inventory::plus),
        )
        _result.value = result
        return result
    }

    private fun showsRoute(router: dev.dockside.router.RouterService, route: String): Boolean {
        val current = router.current.value?.display ?: return false
        return current == route || current.endsWith(" › $route") || current.trimEnd('/') == route.trimEnd('/')
    }

    private suspend fun waitForRoute(router: dev.dockside.router.RouterService, route: String): Boolean {
        repeat(20) { attempt ->
            if (showsRoute(router, route)) return true
            if (attempt % 3 == 2) router.refresh()
            kotlinx.coroutines.delay(300)
        }
        return showsRoute(router, route)
    }

    /**
     * Watches the screen for content that keeps moving (WCAG 2.2.2) or flashes (WCAG 2.3.1), and maps
     * it to components. Returns the issues and the moving regions; null without a device stream.
     */
    suspend fun watchScreen(platform: DevicePlatform): Pair<List<A11yIssue>, List<MotionDetector.Region>>? {
        val session = DeviceManager.getInstance(project).session.value ?: return null
        val watched = MotionDetector.watch(session)
        return (regionIssues(watched.moving, "moving", platform) + regionIssues(watched.flashing.orEmpty(), "flashing", platform)) to watched.moving
    }

    /**
     * Watches the screen again with Reduce Motion on: what still moves ignores the setting. The
     * setting is put back as it was in [original] (the current settings by default).
     */
    suspend fun reduceMotionIssues(
        platform: DevicePlatform,
        original: dev.dockside.settings.DeviceSettingsService.DisplaySnapshot? = null,
    ): List<A11yIssue> {
        val session = DeviceManager.getInstance(project).session.value ?: return emptyList()
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(project)
        val before = original ?: settings.displaySnapshot()
        return try {
            settings.setReduceMotion(true)
            // Apps hear about it through a notification (iOS) or on their next animation (Android).
            kotlinx.coroutines.delay(2000)
            regionIssues(MotionDetector.watch(session).moving, "reduce-motion", platform)
        } finally {
            runCatching { settings.restoreDisplay(before) }
            kotlinx.coroutines.delay(1000)
        }
    }

    /** Maps screen regions to the components drawn there, as issues of [kind] (moving, flashing, reduce-motion). */
    private suspend fun regionIssues(regions: List<MotionDetector.Region>, kind: String, platform: DevicePlatform): List<A11yIssue> {
        if (regions.isEmpty()) return emptyList()
        val args = buildJsonObject {
            put("platform", if (platform == DevicePlatform.ANDROID) "android" else "ios")
            put("regions", JsonArray(regions.map { r ->
                buildJsonObject {
                    put("x", r.x); put("y", r.y); put("width", r.width); put("height", r.height); put("seconds", r.seconds); put("kind", kind)
                }
            }))
        }
        val shot = screenshot()
        val raw = runCatching { RuntimeBridge.getInstance(project).callAsync("motionIssues", args, timeoutMillis = 30_000) }.getOrNull() as? JsonObject
            ?: return emptyList()
        return parse(raw, platform).issues.map { it.copy(capture = shot) }
    }

    /**
     * The audit, content moving or flashing on its own (and with Reduce Motion on), then the same
     * screen under the conditions people use: the largest text size, dark mode, Increase Contrast
     * (iOS) and landscape. Issues each condition introduces are added; the device's settings are put
     * back afterwards, even if a step fails.
     */
    suspend fun fullAudit(steps: Set<String>? = null, progress: (String) -> Unit = {}): AuditResult? {
        /** [steps]: only these (motion, text, display, spacing, dark, contrast, landscape, rtl, talkback); all by default. */
        fun step(name: String) = steps == null || name in steps
        val bridge = RuntimeBridge.getInstance(project)
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(project)
        val devices = DeviceManager.getInstance(project)
        progress("Checking the screen…")
        val base = audit() ?: return null
        val added = mutableListOf<A11yIssue>()
        val known = base.issues.map { it.rule to it.id }.toMutableSet()
        // Moving and flashing content first, before setting changes re-render the screen.
        if (step("motion")) progress("Watching for moving and flashing content…")
        val watched = if (step("motion")) watchScreen(base.platform) else null
        val moving = watched?.second.orEmpty()
        added += watched?.first.orEmpty()
        val original = runCatching { settings.displaySnapshot() }.getOrNull() ?: return base.copy(issues = (base.issues + added).sortedBy { it.severity.ordinal }).also { _result.value = it }
        suspend fun settle() = kotlinx.coroutines.delay(3000)
        var walk: TalkBackWalk.Walk? = null
        // Android recreates the activity, and the app's root, when the font scale changes: the app
        // starts over on its first screen. Put back what was on screen: the open preview, or the route.
        val previews = dev.dockside.preview.PreviewService.getInstance(project)
        val router = dev.dockside.router.RouterService.getInstance(project)
        val previewing = previews.open.value
        val route = router.current.value?.display
        suspend fun restoreScreen() {
            if (previewing != null) {
                runCatching { previews.show(previewing) }
            } else if (route != null && router.current.value?.display != route) {
                router.open(route)
                kotlinx.coroutines.delay(2000)
            }
        }
        /** [rename]: the rule layout problems are reported under (text spacing); [mirrored]: right-to-left. */
        suspend fun layoutChange(
            context: String, textSizeIncreased: Boolean, change: suspend () -> Boolean, undo: suspend () -> Unit,
            mirrored: Boolean = false, rename: String? = null, reopens: Boolean = true,
        ) {
            val before = runCatching { bridge.callAsync("layoutSnapshot", timeoutMillis = 30_000) }.getOrNull() ?: return
            try {
                if (!change()) return
                settle()
                // [reopens]: the change may have restarted the app or recreated its screen.
                if (reopens) restoreScreen()
                val args = buildJsonObject {
                    put("before", before)
                    put("context", context)
                    put("textSizeIncreased", textSizeIncreased)
                    put("mirrored", mirrored)
                    put("spacing", rename == "text-spacing")
                }
                // The frames are measured on the changed screen (larger text, landscape): so is the picture.
                val shot = screenshot()
                val raw = runCatching { bridge.callAsync("layoutCompare", args, timeoutMillis = 60_000) }.getOrNull() as? JsonObject
                if (raw != null) added += parse(raw, base.platform).issues.map { issue ->
                    issue.copy(capture = shot, rule = if (rename != null && issue.rule in LAYOUT_RULES) rename else issue.rule)
                }
            } finally {
                undo()
                settle()
                if (reopens) restoreScreen()
            }
        }
        suspend fun contrastUnder(context: String, change: suspend () -> Unit) {
            try {
                change()
                settle()
                restoreScreen()
                val again = audit() ?: return
                again.issues.filter { it.rule in CONTRAST_RULES && (it.rule to it.id) !in known }.forEach { issue ->
                    known += issue.rule to issue.id
                    added += issue.copy(message = "$context: ${issue.message}", capture = again.screenshot)
                }
            } finally {
                runCatching { settings.restoreDisplay(original) }
                settle()
                restoreScreen()
            }
        }
        try {
            if (moving.isNotEmpty()) {
                progress("Checking with Reduce Motion on…")
                added += reduceMotionIssues(base.platform, original)
            }
            if (step("text")) {
                progress("Checking at the largest text size…")
                layoutChange(A11yIssue.LARGEST_TEXT, true, { settings.setLargestTextSize(); true }, { settings.restoreDisplay(original) })
            }
            if (base.platform == DevicePlatform.ANDROID && step("display")) {
                progress("Checking at the largest display size…")
                layoutChange(A11yIssue.DISPLAY_SIZE, false, { settings.setLargestDisplaySize() }, { settings.restoreDisplay(original) })
            }
            if (step("spacing")) {
                progress("Checking with increased text spacing…")
                layoutChange(A11yIssue.TEXT_SPACING, false, { textSpacing(true) }, { textSpacing(false) }, rename = "text-spacing", reopens = false)
            }
            if (!original.dark && step("dark")) {
                progress("Checking in dark mode…")
                contrastUnder(A11yIssue.DARK_MODE) { settings.setAppearance(dev.dockside.settings.Appearance.DARK) }
            }
            if (base.platform == DevicePlatform.IOS && original.increaseContrast == false && step("contrast")) {
                progress("Checking with Increase Contrast on…")
                contrastUnder(A11yIssue.INCREASED_CONTRAST) { settings.setIncreaseContrast(true) }
            }
            if (devices.session.value?.capabilities?.rotation == true && step("landscape")) {
                progress("Checking in landscape…")
                layoutChange(
                    A11yIssue.LANDSCAPE, false,
                    { devices.input { it.rotate(dev.dockside.device.Orientation.LANDSCAPE_LEFT) }; true },
                    { devices.input { it.rotate(dev.dockside.device.Orientation.PORTRAIT) } },
                )
            }
            if (AppRunner.getInstance(project).state.value is dev.dockside.project.RunState.Launched && step("rtl")) {
                progress("Checking in right-to-left layout…")
                layoutChange(A11yIssue.RIGHT_TO_LEFT, false, { direction(rtl = true) }, { direction(rtl = false) }, mirrored = true)
            }
            val device = devices.selected.value
            val adb = device?.let { if (it.platform == DevicePlatform.ANDROID) devices.android.adbFor(it) else null }
            val session = devices.session.value
            if (adb != null && session != null && session.capabilities.interactive && step("talkback")) {
                progress("Swiping through the screen with TalkBack…")
                // The screen as the model sees it now, to compare with what TalkBack reads.
                val model = audit()?.focus ?: base.focus
                val appId = (AppRunner.getInstance(project).state.value as? dev.dockside.project.RunState.Launched)?.appId
                walk = runCatching { TalkBackWalk.walk(adb, session, appId) }
                    .onFailure { com.intellij.openapi.diagnostic.Logger.getInstance(AccessibilityService::class.java).warn("TalkBack run failed", it) }
                    .getOrNull()
                walk?.notes?.forEach { com.intellij.openapi.diagnostic.Logger.getInstance(AccessibilityService::class.java).info("TalkBack run: $it") }
                walk?.let { w -> added += TalkBackWalk.issues(w, model).map { it.copy(message = "${A11yIssue.TALKBACK}: ${it.message}") } }
            }
        } finally {
            runCatching { settings.restoreDisplay(original) }
        }
        // The screen as it is now (after restoring), plus what the conditions revealed.
        val now = audit() ?: base
        val result = now.copy(issues = (now.issues + added).distinctBy { Triple(it.rule, it.id, it.message) }.sortedBy { it.severity.ordinal }, full = true, talkback = walk?.steps)
        _result.value = result
        return result
    }

    /** Turns the WCAG 1.4.12 text spacing on or off in the app (re-rendering it). */
    private suspend fun textSpacing(on: Boolean): Boolean {
        val raw = runCatching { RuntimeBridge.getInstance(project).callAsync("setTextSpacing", buildJsonObject { put("on", on) }, timeoutMillis = 30_000) }.getOrNull() as? JsonObject
        val patched = (raw?.get("patched") as? JsonPrimitive)?.intOrNull ?: 0
        if (patched == 0) com.intellij.openapi.diagnostic.Logger.getInstance(AccessibilityService::class.java).info("Text spacing could not be applied: $raw")
        return patched > 0
    }

    /**
     * Switches the app's layout direction: React Native applies it when the app starts, so the app is
     * restarted and Dockside waits for it to connect again.
     */
    private suspend fun direction(rtl: Boolean): Boolean {
        val bridge = RuntimeBridge.getInstance(project)
        val raw = runCatching { bridge.callAsync("setDirection", buildJsonObject { put("rtl", rtl) }, timeoutMillis = 15_000) }.getOrNull() as? JsonObject
        if ((raw?.get("ok") as? JsonPrimitive)?.booleanOrNull != true) return false
        // isRTL is the direction the app started with: already as wanted, nothing to restart.
        if ((raw["isRTL"] as? JsonPrimitive)?.booleanOrNull == rtl) return true
        if (!AppRunner.getInstance(project).relaunch()) return false
        // The old connection goes away first; then the restarted app answers.
        kotlinx.coroutines.delay(3000)
        val connected = kotlinx.coroutines.withTimeoutOrNull(90_000) {
            while (runCatching { bridge.call("ping") }.getOrNull() != JsonPrimitive("pong")) kotlinx.coroutines.delay(500)
            true
        } == true
        // The app registers its screens and previews as it loads.
        kotlinx.coroutines.delay(3000)
        return connected
    }

    /** Opens the code that creates the element: its creation site, or the owning component. */
    suspend fun open(issue: A11yIssue): Boolean {
        val inspector = InspectorService.getInstance(project)
        if (issue.file != null) return inspector.open(InspectedComponent(issue.element, false, StackFrame(issue.element, issue.file.path, issue.line, 0)))
        return openSite(issue.site, issue.owners, issue.component)
    }

    suspend fun open(stop: FocusStop): Boolean = openSite(stop.site, stop.owners, stop.component)

    private suspend fun openSite(site: JsonObject?, owners: List<Pair<Int, String>>, name: String): Boolean {
        val inspector = InspectorService.getInstance(project)
        val location: StackFrame? = site?.let { inspector.location(it) }
            ?: owners.firstNotNullOfOrNull { (id, _) -> dev.dockside.components.ComponentTreeService.getInstance(project).details(id)?.let { it.usage ?: it.location } }
        return location != null && inspector.open(InspectedComponent(name, false, location))
    }

    companion object {
        private val CONTRAST_RULES = setOf("low-contrast", "non-text-contrast")
        private val LAYOUT_RULES = setOf("text-clipped", "text-overlap", "content-offscreen", "text-truncated")

        fun getInstance(project: Project): AccessibilityService = project.service()

        fun parse(raw: JsonObject, platform: DevicePlatform = DevicePlatform.IOS): AuditResult {
            val root = raw["root"] as? JsonObject
            val rootW = (root?.get("width") as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val rootH = (root?.get("height") as? JsonPrimitive)?.doubleOrNull ?: 0.0
            fun frame(o: JsonObject): NormalizedRect? = (o["frame"] as? JsonObject)?.takeIf { rootW > 0 && rootH > 0 }?.let { f ->
                NormalizedRect(f.num("x") / rootW, f.num("y") / rootH, f.num("width") / rootW, f.num("height") / rootH)
            }
            fun owners(o: JsonObject) = (o["owners"] as? JsonArray).orEmpty().mapNotNull { owner ->
                val ow = owner as? JsonObject ?: return@mapNotNull null
                (ow["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null) to (ow["name"].str() ?: "Anonymous")
            }
            val issues = (raw["issues"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                A11yIssue(
                    rule = o["rule"].str() ?: "unknown",
                    severity = when (o["severity"].str()) {
                        "error" -> IssueSeverity.ERROR
                        "warning" -> IssueSeverity.WARNING
                        else -> IssueSeverity.INFO
                    },
                    message = o["message"].str().orEmpty(),
                    id = o["id"]?.jsonPrimitive?.intOrNull ?: 0,
                    owners = owners(o),
                    element = o["element"].str() ?: "View",
                    frame = frame(o),
                    site = o["site"] as? JsonObject,
                )
            }.sortedBy { it.severity.ordinal }
            val focus = (raw["focus"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                FocusStop(
                    order = o["order"]?.jsonPrimitive?.intOrNull ?: 0,
                    id = o["id"]?.jsonPrimitive?.intOrNull ?: 0,
                    element = o["element"].str() ?: "View",
                    owners = owners(o),
                    frame = frame(o),
                    site = o["site"] as? JsonObject,
                    label = o["label"].str().orEmpty(),
                    role = o["role"].str(),
                    announcement = o["announcement"].str().orEmpty(),
                    interactive = o["interactive"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
            val inventory = (raw["inventory"] as? JsonObject)?.let { inv ->
                fun n(k: String) = (inv[k] as? JsonPrimitive)?.intOrNull ?: 0
                Inventory(n("texts"), n("images"), n("inputs"), n("videos"), n("interactive"))
            }
            return AuditResult(issues, (raw["checked"] as? JsonPrimitive)?.intOrNull ?: 0, focus, platform, inventory = inventory)
        }

        /**
         * Text over images or translucent backgrounds (the runtime's pixelChecks), measured on the
         * screen [image]: issues where the contrast is below what is needed.
         */
        fun pixelContrastIssues(raw: JsonObject, image: java.awt.image.BufferedImage): List<A11yIssue> {
            val root = raw["root"] as? JsonObject ?: return emptyList()
            val rootW = root.num("width")
            val rootH = root.num("height")
            if (rootW <= 0 || rootH <= 0) return emptyList()
            return (raw["pixelChecks"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val f = o["frame"] as? JsonObject ?: return@mapNotNull null
                val frame = NormalizedRect(f.num("x") / rootW, f.num("y") / rootH, f.num("width") / rootW, f.num("height") / rootH)
                val rgba = (o["color"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull } ?: return@mapNotNull null
                if (rgba.size < 3) return@mapNotNull null
                val color = (rgba[0].toInt() shl 16) or (rgba[1].toInt() shl 8) or rgba[2].toInt()
                val needed = o.num("needed").takeIf { it > 0 } ?: 4.5
                val ratio = PixelContrast.measure(image, PixelContrast.Candidate(frame, color, needed)) ?: return@mapNotNull null
                if (ratio >= needed) return@mapNotNull null
                val icon = o["icon"]?.jsonPrimitive?.booleanOrNull == true
                val behind = if (o["behind"].str() == "image") "the image behind it" else "the translucent background behind it"
                val text = o["text"].str().orEmpty()
                A11yIssue(
                    rule = if (icon) "non-text-contrast" else "low-contrast",
                    severity = if (icon) IssueSeverity.WARNING else IssueSeverity.ERROR,
                    message = "Measured on the screen: ${if (icon) "the icon" else "\"$text\""} has about ${"%.2f".format(java.util.Locale.ROOT, ratio)}:1 contrast with $behind; at least ${"%.1f".format(java.util.Locale.ROOT, needed).removeSuffix(".0")}:1 is needed. Darken or blur the image under the text, or give the text a solid background.",
                    id = o["id"]?.jsonPrimitive?.intOrNull ?: 0,
                    owners = (o["owners"] as? JsonArray).orEmpty().mapNotNull { owner ->
                        val ow = owner as? JsonObject ?: return@mapNotNull null
                        (ow["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null) to (ow["name"].str() ?: "Anonymous")
                    },
                    element = o["element"].str() ?: "Text",
                    frame = frame,
                    site = o["site"] as? JsonObject,
                )
            }
        }

        private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()
        private fun JsonObject.num(key: String): Double = (this[key] as? JsonPrimitive)?.doubleOrNull ?: 0.0
    }
}

/** Accessibility checks of the app's configuration files. */
object ConfigChecks {
    private const val MESSAGE = "The app only runs in %s: people who cannot rotate their device (e.g. mounted on a wheelchair) need both orientations, unless one is essential."

    /** Orientation locks (EN 301 549 11.1.3.4, WCAG 1.3.4) for the platform being run. */
    fun orientationLocks(root: File, platform: DevicePlatform): List<A11yIssue> {
        val issues = mutableListOf<A11yIssue>()
        fun issue(file: File, line: Int, what: String) = A11yIssue(
            "orientation-lock", IssueSeverity.WARNING, MESSAGE.format(what), 0, emptyList(), file.name, null, null, file, line,
        )
        // Expo config (applies to both platforms unless overridden by native projects).
        val appJson = File(root, "app.json")
        if (appJson.isFile) {
            val text = appJson.readText()
            val orientation = runCatching {
                dev.dockside.cdp.CdpClient.json.parseToJsonElement(text).jsonObject["expo"]?.jsonObject?.get("orientation").str()
            }.getOrNull()
            if (orientation == "portrait" || orientation == "landscape") {
                issues += issue(appJson, lineOf(text, "\"orientation\""), "$orientation (app.json \"orientation\")")
            }
        }
        if (platform == DevicePlatform.ANDROID) {
            val manifest = File(root, "android/app/src/main/AndroidManifest.xml")
            if (manifest.isFile) {
                val text = manifest.readText()
                Regex("""android:screenOrientation="(portrait|landscape|sensorPortrait|sensorLandscape|userPortrait|userLandscape|reversePortrait|reverseLandscape)"""")
                    .find(text)?.let { m -> issues += issue(manifest, lineOf(text, m.value), "${m.groupValues[1]} (android:screenOrientation)") }
            }
        } else {
            File(root, "ios").listFiles { f -> f.isDirectory }?.forEach { dir ->
                val plist = File(dir, "Info.plist")
                if (!plist.isFile) return@forEach
                val text = plist.readText()
                val block = Regex("""<key>UISupportedInterfaceOrientations</key>\s*<array>(.*?)</array>""", RegexOption.DOT_MATCHES_ALL).find(text) ?: return@forEach
                val values = Regex("""UIInterfaceOrientation(\w+)""").findAll(block.groupValues[1]).map { it.groupValues[1] }.toSet()
                val portrait = values.any { it.startsWith("Portrait") }
                val landscape = values.any { it.startsWith("Landscape") }
                if (values.isNotEmpty() && portrait != landscape) {
                    issues += issue(plist, lineOf(text, "UISupportedInterfaceOrientations"), "${if (portrait) "portrait" else "landscape"} (Info.plist UISupportedInterfaceOrientations)")
                }
            }
        }
        return issues
    }

    private val SENSORS = Regex("""(?:from\s*|require\(\s*)['"](expo-sensors|react-native-sensors|react-native-shake|react-native-shake-event|expo-device-motion)['"]""")
    private val SENSOR_USE = Regex("""\b(Accelerometer|DeviceMotion|Gyroscope|Magnetometer|RNShake|ShakeEvent)\b""")
    private val SOURCE_DIRS = setOf("node_modules", "android", "ios", ".expo", "build", "dist", ".git", "web-build", ".dockside")

    /**
     * Motion actuation (EN 301 549 11.2.5.4, WCAG 2.5.4): code that reacts to moving or shaking the
     * device. Each use is listed once per file, to check there is also a button for the action and a
     * way to turn the motion response off.
     */
    fun motionActuation(root: File): List<A11yIssue> {
        val issues = mutableListOf<A11yIssue>()
        val files = root.walkTopDown().onEnter { it == root || it.name !in SOURCE_DIRS }
            .filter { it.isFile && it.extension in setOf("js", "jsx", "ts", "tsx") }.take(3000)
        for (file in files) {
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            val import = SENSORS.find(text) ?: continue
            val uses = SENSOR_USE.findAll(text).map { it.value }.distinct().toList()
            val what = uses.ifEmpty { listOf(import.groupValues[1]) }.joinToString(", ")
            issues += A11yIssue(
                "motion-actuation", IssueSeverity.WARNING,
                "Reacts to moving or shaking the device ($what, from ${import.groupValues[1]}). People who cannot move the device, or whose device is mounted, need another way: also offer the action as a button, and let people turn the motion response off (unless motion is essential, like a step counter).",
                0, emptyList(), file.name, null, null, file, lineOf(text, import.value),
            )
        }
        return issues
    }

    private fun lineOf(text: String, needle: String): Int = text.substring(0, text.indexOf(needle).coerceAtLeast(0)).count { it == '\n' } + 1
}
