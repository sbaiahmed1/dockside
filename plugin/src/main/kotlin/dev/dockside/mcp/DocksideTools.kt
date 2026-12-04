package dev.dockside.mcp

import com.intellij.openapi.project.Project
import dev.dockside.device.DeviceManager
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.SessionStatus
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.InspectorService
import dev.dockside.logs.LogLevel
import dev.dockside.logs.LogService
import dev.dockside.network.NetworkService
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.recording.RecordingService
import dev.dockside.router.RouterService
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.settings.Appearance
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import kotlin.time.Duration.Companion.minutes

/** A tool's answer that the agent should see as a mistake to correct, not a failure of the tool. */
class ToolError(message: String) : Exception(message)

class ToolParam(val name: String, val type: Type, val description: String?, val default: Any?) {
    enum class Type(val json: String) { STRING("string"), NUMBER("number"), INTEGER("integer"), BOOLEAN("boolean") }

    val required: Boolean get() = default == null
}

/** What a tool returns: text, and for a screenshot the picture itself. */
class ToolOutput(val text: String, val image: File? = null)

class DocksideTool(
    val name: String,
    val description: String,
    val params: List<ToolParam>,
    val run: suspend (Project, ToolArgs) -> ToolOutput,
) {
    /** The tool's arguments as a JSON schema, as MCP lists them. */
    fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            for (p in params) putJsonObject(p.name) {
                put("type", p.type.json)
                p.description?.let { put("description", it) }
                when (val d = p.default) {
                    is String -> put("default", d)
                    is Number -> put("default", d)
                    is Boolean -> put("default", d)
                }
            }
        }
        put("required", buildJsonArray { params.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } })
    }
}

/** A call's arguments, read by the tool's own parameters (their types and defaults). */
class ToolArgs(private val values: JsonObject, private val params: List<ToolParam>) {
    private fun raw(name: String): JsonPrimitive? = (values[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }

    private fun default(name: String): Any =
        params.firstOrNull { it.name == name }?.default ?: throw ToolError("Missing argument $name.")

    fun string(name: String): String = raw(name)?.content ?: default(name) as String

    fun double(name: String): Double = raw(name)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() ?: throw ToolError("$name must be a number.") }
        ?: (default(name) as Number).toDouble()

    fun int(name: String): Int = raw(name)?.let { (it.longOrNull ?: it.content.toDoubleOrNull()?.toLong())?.toInt() ?: throw ToolError("$name must be a whole number.") }
        ?: (default(name) as Number).toInt()

    fun boolean(name: String): Boolean = raw(name)?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() ?: throw ToolError("$name must be true or false.") }
        ?: default(name) as Boolean
}

/**
 * Dockside's tools for AI agents: see and drive the device, read the app's logs and network traffic,
 * inspect components and run the app. Coordinates are fractions (0..1) of the screen as displayed.
 *
 * One list for every way they are offered: Dockside's own MCP server ([DocksideMcpServer], which
 * the `dockside-mcp` package connects Claude and other agents to) and the IDE's MCP server
 * ([DocksideMcpToolset]).
 */
object DocksideTools {
    /** Version of what the plugin and `dockside-mcp` say to each other; raised when that changes incompatibly. */
    const val PROTOCOL = 1

    fun find(name: String): DocksideTool? = all.firstOrNull { it.name == name }

    suspend fun call(project: Project, name: String, arguments: JsonObject): ToolOutput {
        val tool = find(name) ?: throw ToolError("Unknown tool $name.")
        tool.params.filter { it.required && (arguments[it.name] == null || arguments[it.name] is JsonNull) }
            .takeIf { it.isNotEmpty() }?.let { missing -> throw ToolError("Missing argument ${missing.joinToString { it.name }}.") }
        return tool.run(project, ToolArgs(arguments, tool.params))
    }

    internal fun tool(name: String, description: String, vararg params: ToolParam, run: suspend (Project, ToolArgs) -> String) =
        DocksideTool(name, description, params.toList()) { project, args -> ToolOutput(run(project, args)) }

    internal fun str(name: String, description: String? = null, default: String? = null) = ToolParam(name, ToolParam.Type.STRING, description, default)
    internal fun num(name: String, description: String? = null, default: Double? = null) = ToolParam(name, ToolParam.Type.NUMBER, description, default)
    internal fun int(name: String, description: String? = null, default: Int? = null) = ToolParam(name, ToolParam.Type.INTEGER, description, default)
    internal fun bool(name: String, description: String? = null, default: Boolean? = null) = ToolParam(name, ToolParam.Type.BOOLEAN, description, default)

    internal fun requireSession(project: Project) =
        DeviceManager.getInstance(project).session.value?.takeIf { it.status.value is SessionStatus.Streaming }
            ?: throw ToolError("No device is streaming. Select a device in the Dockside tool window or call rn_select_device.")

    internal fun requireApp(project: Project) {
        if (RuntimeBridge.getInstance(project).client == null) throw ToolError("The app is not connected. Run it first.")
    }

    /** Lazy: [DebugTools] uses this object's helpers while it is built. */
    val all: List<DocksideTool> by lazy { listOf(
        tool("rn_list_devices", "Lists iOS simulators, Android emulators and connected physical iPhones, iPads and Android phones, marking running (or connected) ones and the selected one.") { project, _ ->
            val manager = DeviceManager.getInstance(project)
            manager.refresh().join()
            val selected = manager.selected.value?.id
            val list = manager.devices.value.joinToString("\n") { d ->
                "${d.id}\t${d.name}\t${d.osVersion}\t${if (d.running) "running" else "off"}${if (d.id == selected) "\tselected" else ""}"
            }.ifEmpty { "No devices found." }
            // A platform that could not be listed says why (its devices are missing above).
            val problems = manager.problems.value
            if (problems.isEmpty()) list else list + "\n\nProblems:\n" + problems.joinToString("\n")
        },

        tool("rn_select_device", "Selects a device (booting it if needed) and shows it in the Dockside tool window.",
            str("id", "Device id from rn_list_devices (simulator UDID or AVD name)")) { project, args ->
            val id = args.string("id")
            val manager = DeviceManager.getInstance(project)
            val device = manager.devices.value.firstOrNull { it.id == id } ?: throw ToolError("Unknown device $id")
            manager.select(device)
            // Until the device's own session opens, the session is still the previous device's.
            var failure: String? = null
            var streaming = false
            withTimeoutOrNull(5.minutes) {
                while (true) {
                    val status = manager.session.value?.takeIf { it.device.id == device.id }?.status?.value
                    if (status is SessionStatus.Streaming) { streaming = true; break }
                    if (status is SessionStatus.Failed) { failure = status.message; break }
                    delay(300)
                }
            }
            failure?.let { throw ToolError("Could not show ${device.label}: $it") }
            if (streaming) "Selected ${device.label}." else "Selected ${device.label}, but it is not streaming yet."
        },

        DocksideTool("rn_screenshot", "Saves a PNG screenshot of the device screen and returns its path (open the file to see it).", emptyList()) { project, _ ->
            requireSession(project)
            val file = RecordingService.getInstance(project).screenshot()
            val image = javax.imageio.ImageIO.read(file)
            ToolOutput("${file.absolutePath} (${image.width}x${image.height})", file)
        },

        tool("rn_tap", "Taps the device screen at a point given as fractions of its width and height.",
            num("x", "0 = left edge, 1 = right edge"), num("y", "0 = top edge, 1 = bottom edge")) { project, args ->
            val x = args.double("x")
            val y = args.double("y")
            val session = requireSession(project)
            val point = TouchPoint(x.coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0))
            val timeline = dev.dockside.timeline.TimelineService.getInstance(project)
            TouchEvent(TouchPhase.DOWN, listOf(point)).also { session.touch(it); timeline.onTouch(it, "agent") }
            delay(60)
            TouchEvent(TouchPhase.UP, listOf(point)).also { session.touch(it); timeline.onTouch(it, "agent") }
            "Tapped ($x, $y)."
        },

        tool("rn_swipe", "Swipes between two points (fractions of the screen). Swipe up (fromY > toY) to scroll content down.",
            num("fromX"), num("fromY"), num("toX"), num("toY"), int("durationMs", "Duration in milliseconds", 300)) { project, args ->
            val fromX = args.double("fromX"); val fromY = args.double("fromY")
            val toX = args.double("toX"); val toY = args.double("toY")
            val session = requireSession(project)
            val steps = (args.int("durationMs") / 16).coerceIn(4, 120)
            val timeline = dev.dockside.timeline.TimelineService.getInstance(project)
            TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(fromX, fromY))).also { session.touch(it); timeline.onTouch(it, "agent") }
            for (i in 1..steps) {
                delay(16)
                val t = i.toDouble() / steps
                session.touch(TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(fromX + (toX - fromX) * t, fromY + (toY - fromY) * t))))
            }
            TouchEvent(TouchPhase.UP, listOf(TouchPoint(toX, toY))).also { session.touch(it); timeline.onTouch(it, "agent") }
            "Swiped."
        },

        tool("rn_type_text", "Types text into the focused field. Use rn_press_key for Enter, Backspace, arrows.", str("text")) { project, args ->
            val text = args.string("text")
            requireSession(project).key(KeyInput.Text(text))
            dev.dockside.timeline.TimelineService.getInstance(project).onKey(KeyInput.Text(text), "agent")
            "Typed ${text.length} characters."
        },

        tool("rn_press_key", "Presses a special key: Enter, Escape, Backspace, Tab, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight.", str("key")) { project, args ->
            val key = args.string("key")
            val special = SpecialKey.entries.firstOrNull { it.domKey.equals(key, ignoreCase = true) } ?: throw ToolError("Unknown key $key")
            requireSession(project).key(KeyInput.Special(special))
            dev.dockside.timeline.TimelineService.getInstance(project).onKey(KeyInput.Special(special), "agent")
            "Pressed $key."
        },

        tool("rn_press_button", "Presses a hardware button: home, back (Android), app_switch (Android), lock, volume_up, volume_down.", str("button")) { project, args ->
            val button = args.string("button")
            val hardware = HardwareButton.entries.firstOrNull { it.name.equals(button, ignoreCase = true) } ?: throw ToolError("Unknown button $button")
            val session = requireSession(project)
            if (hardware !in session.capabilities.buttons) throw ToolError("$button is not available on this device.")
            session.button(hardware)
            dev.dockside.timeline.TimelineService.getInstance(project).note(dev.dockside.timeline.Lane.INPUT, "Button $button", "agent")
            "Pressed $button."
        },

        tool("rn_run_app", "Builds (only when native code changed), installs and launches the app on the selected device, and waits for it. For an app with flavours (see rn_flavors), runs the chosen one, or the one given.",
            bool("rebuild", "Force a native rebuild", false),
            str("flavor", "Flavour to run (a name from rn_flavors, e.g. int); empty for the one chosen in the IDE", "")) { project, args ->
            val flavor = args.string("flavor")
            if (flavor.isNotBlank()) {
                try {
                    dev.dockside.project.FlavorService.getInstance(project).choose(flavor)
                } catch (e: IllegalArgumentException) {
                    throw ToolError(e.message ?: "Unknown flavour $flavor")
                }
            }
            val runner = AppRunner.getInstance(project)
            runner.run(forceRebuild = args.boolean("rebuild")).join()
            when (val state = runner.state.value) {
                is RunState.Launched -> {
                    // Return once the app's JavaScript is reachable, so logs/inspection work right away.
                    val bridge = RuntimeBridge.getInstance(project)
                    val connected = withTimeoutOrNull(45_000) {
                        while (bridge.state.value !is dev.dockside.runtime.BridgeState.Connected) delay(250)
                        true
                    } == true
                    "Launched ${state.appId} on ${state.device.label}." +
                        if (connected) " The app is connected." else " The app has not connected to the IDE yet."
                }
                is RunState.Failed -> throw ToolError("${state.message}\n${runner.lastBuildOutput.takeLast(3000)}")
                else -> state.toString()
            }
        },

        tool("rn_flavors", "The app's flavours (environments such as int / qua / prd, declared in app.config.ts through process.env, package.json scripts, .env.<name> files or eas.json profiles): each with its variables, the default and the one Run App uses. Give select to choose the flavour for the next runs.",
            str("select", "Flavour to choose for the next runs; empty to only list them", "")) { project, args ->
            val select = args.string("select")
            val service = dev.dockside.project.FlavorService.getInstance(project)
            if (select.isNotBlank()) {
                try {
                    service.choose(select)
                } catch (e: IllegalArgumentException) {
                    throw ToolError(e.message ?: "Unknown flavour $select")
                }
            } else {
                service.refresh()
            }
            dev.dockside.project.FlavorService.describe(service.flavors.value, service.selectedName.value)
        },

        tool("rn_reload", "Reloads the app's JavaScript.") { project, _ ->
            AppRunner.getInstance(project).reload().join()
            "Reload requested."
        },

        tool("rn_logs", "Returns recent JavaScript console output and uncaught errors, with source locations.",
            str("level", "Minimum level: debug, log, info, warn, error", "log"),
            int("limit", "Maximum number of entries, newest last", 100)) { project, args ->
            val level = args.string("level")
            val minimum = LogLevel.entries.firstOrNull { it.name.equals(level, ignoreCase = true) } ?: LogLevel.LOG
            val entries = LogService.getInstance(project).snapshot().filter { it.level >= minimum }.takeLast(args.int("limit").coerceIn(1, 1000))
            entries.joinToString("\n") { e ->
                val where = e.location?.let { " (${it.file}:${it.line})" }.orEmpty()
                "[${e.level}] ${e.text}$where"
            }.ifEmpty { "No log entries." }
        },

        tool("rn_network_requests", "Lists recent network requests made by the app.",
            int("limit", "Maximum number, newest last", 50)) { project, args ->
            NetworkService.getInstance(project).all().takeLast(args.int("limit").coerceIn(1, 500)).joinToString("\n") { r ->
                "${r.id}\t${r.method}\t${r.status ?: r.error ?: "pending"}\t${r.durationMillis?.let { "${it}ms" } ?: ""}\t${r.url}"
            }.ifEmpty { "No requests." }
        },

        tool("rn_network_request_details", "Headers and bodies of one request from rn_network_requests, and the request as a cURL command. Send it again, changed or not, with rn_network_resend.", str("id")) { project, args ->
            val id = args.string("id")
            val service = NetworkService.getInstance(project)
            val r = service.all().firstOrNull { it.id == id } ?: throw ToolError("Unknown request $id")
            val body = service.loadBody(r)
            buildString {
                appendLine("${r.method} ${r.url}")
                appendLine("Status: ${r.status ?: "-"} ${r.statusText} ${r.error.orEmpty()}")
                appendLine("Request headers: ${r.requestHeaders}")
                r.requestBody?.let { appendLine("Request body: ${it.take(20_000)}") }
                appendLine("Response headers: ${r.responseHeaders}")
                appendLine("Response body: ${body?.take(50_000) ?: "(not available)"}")
                if (!r.isWebSocket) appendLine("cURL:\n${dev.dockside.network.RequestReplay.curl(r)}")
            }
        },

        tool("rn_inspect_at", "Finds the React components at a point of the screen (fractions) and where they are defined in the source.",
            num("x"), num("y")) { project, args ->
            val inspector = InspectorService.getInstance(project)
            val inspection = inspector.inspectAt(TouchPoint(args.double("x"), args.double("y")))
                ?: throw ToolError("No React component found. Is the app running in development mode?")
            if (inspector.mode.value) inspector.shown.value = inspection.highlight
            buildString {
                inspection.highlight?.let { appendLine("Bounds (fractions): x=%.3f y=%.3f w=%.3f h=%.3f".format(java.util.Locale.ROOT, it.x, it.y, it.width, it.height)) }
                inspection.components.take(15).forEach { c ->
                    appendLine("${c.name}${c.location?.let { "  ${it.file}:${it.line}" }.orEmpty()}")
                }
            }
        },

        tool("rn_inspect_mode", "Switches Inspect Element on the device panel on or off. While on, the user's pointer inspects components instead of touching the device, and rn_inspect_at outlines what it found.",
            bool("on", "true to switch it on, false to switch it off")) { project, args ->
            val on = args.boolean("on")
            InspectorService.getInstance(project).setMode(on)
            if (on) "Inspect Element is on." else "Inspect Element is off."
        },

        tool("rn_current_route", "The app's current navigation route and the known routes.") { project, _ ->
            val router = RouterService.getInstance(project)
            router.refresh()
            delay(500)
            "Current: ${router.current.value?.display ?: "unknown"}\nRoutes: ${router.routes.value.joinToString(", ")}"
        },

        tool("rn_navigate", "Navigates the app: a path like /settings (Expo Router), route names separated by /, or a full deep link URL.", str("target")) { project, args ->
            val target = args.string("target")
            RouterService.getInstance(project).open(target)
            "Navigating to $target."
        },

        tool("rn_set_appearance", "Switches the device between light and dark mode.", str("appearance", "light or dark")) { project, args ->
            val appearance = args.string("appearance")
            val value = Appearance.entries.firstOrNull { it.name.equals(appearance, ignoreCase = true) } ?: throw ToolError("Use light or dark.")
            DeviceSettingsService.getInstance(project).setAppearance(value)
            "Appearance set to $appearance."
        },

        tool("rn_evaluate_js", "Evaluates a JavaScript expression in the running app (development builds) and returns its JSON value.", str("expression")) { project, args ->
            requireApp(project)
            runCatching { RuntimeBridge.getInstance(project).evaluate(args.string("expression"))?.toString() ?: "undefined" }
                .getOrElse { throw ToolError("Evaluation failed: ${it.message}") }
        },

        tool("rn_accessibility_audit", "Audits the app's accessibility (EN 301 549 / WCAG) and returns the result as JSON (or JUnit XML for CI). scope: screen (the screen shown), full (also text size, dark mode, landscape, motion, Reduce Motion; takes about a minute) or all (every route). With a saved baseline, issues are marked new or open and fixed ones are listed.",
            str("scope", "screen, full or all", "screen"), str("format", "json or junit", "json")) { project, args ->
            requireApp(project)
            val a11y = dev.dockside.a11y.AccessibilityService.getInstance(project)
            val result = when (args.string("scope").lowercase()) {
                "screen" -> a11y.audit()
                "full" -> a11y.fullAudit()
                "all" -> a11y.auditAllScreens()
                else -> throw ToolError("Use scope screen, full or all.")
            } ?: throw ToolError("Nothing could be audited.")
            val comparison = a11y.baseline.value?.let { dev.dockside.a11y.Baseline.compare(it, result) }
            val app = AppRunner.getInstance(project).app?.name ?: project.name
            val device = DeviceManager.getInstance(project).selected.value?.name ?: "Device"
            when (args.string("format").lowercase()) {
                "junit", "xml" -> dev.dockside.a11y.Exports.junit(result, comparison, app)
                else -> dev.dockside.a11y.Exports.json(result, comparison, app, device)
            }
        },

        tool("rn_release_checks", "Checks the app before a store release and returns the findings, worst first. kind: store (privacy manifest, permission texts, icons, launch screens, versions, unused permissions, target SDK, signing) or security (secrets in the app and its production bundle, tokens in Async Storage / MMKV, plain-HTTP configuration and traffic; the running app is checked too). Each line: severity, area, platform, title, detail, file:line.",
            str("kind", "store or security", "store")) { project, args ->
            val service = dev.dockside.release.ReleaseService.getInstance(project)
            val checks = when (args.string("kind").lowercase()) {
                "store" -> service.storeChecks()
                "security" -> service.securityChecks()
                else -> throw ToolError("Use kind store or security.")
            } ?: throw ToolError("No React Native app in this project.")
            val lines = checks.findings.map { f ->
                listOf(f.severity.name, f.area, f.platform.label, f.title, f.detail, f.file?.let { "${it.path}${if (f.line > 0) ":${f.line}" else ""}" }.orEmpty()).joinToString("\t")
            }
            (checks.notes + lines).joinToString("\n").ifEmpty { "Nothing to report." }
        },

        tool("rn_translations", "The app's translation files (JSON catalogs such as i18next, catalogs written in TypeScript/JavaScript as one object per language, iOS .strings, Android strings.xml) and what needs fixing: keys missing in a language, empty values, values left as in the source language, placeholders that differ from the source, and keys no code uses. One line per problem: catalog, key, language, problem, value, source value, file:line. With catalog and key and language and value, writes that translation instead (added when missing; the file keeps its formatting).",
            str("catalog", "Only this catalog (its name as listed, or part of it); empty for all", ""),
            str("key", "To write a value: the key", ""),
            str("language", "To write a value: the language code, as listed", ""),
            str("value", "To write a value: the text (code for catalogs whose value is a function)", "")) { project, args ->
            val catalog = args.string("catalog"); val key = args.string("key")
            val language = args.string("language"); val value = args.string("value")
            val service = dev.dockside.l10n.TranslationService.getInstance(project)
            val state = service.scan() ?: throw ToolError("No React Native app in this project.")
            val catalogs = state.catalogs.filter { catalog.isBlank() || catalog.lowercase() in it.name.lowercase() }
            if (key.isNotBlank()) {
                val c = catalogs.singleOrNull() ?: throw ToolError("Name one catalog: ${catalogs.joinToString { it.name }.ifEmpty { "none matches" }}")
                if (c.language(language) == null) throw ToolError("${c.name} has no language \"$language\": ${c.languages.joinToString { it.code }}")
                val raw = c.format == dev.dockside.l10n.Translations.Format.CODE &&
                    (c.language(language)?.entries?.get(key) ?: c.sourceLanguage?.entries?.get(key))?.kind == dev.dockside.l10n.Translations.Kind.CODE
                if (!service.setValue(c.id, language, key, value, raw)) throw ToolError("Could not write $key ($language).")
                return@tool "Wrote $key ($language) in ${c.language(language)!!.file.path}."
            }
            if (catalogs.isEmpty()) return@tool "No translation catalogs found."
            val out = StringBuilder()
            for (c in catalogs) {
                val unused = state.unused[c.id].orEmpty()
                out.append("${c.name}\t${c.format.label}\tlanguages ${c.languages.joinToString(" ") { it.code }} (source ${c.source})\t${c.keys.size} keys\n")
                for (k in c.keys) {
                    for (l in c.languages) {
                        val problem = dev.dockside.l10n.Translations.problem(c, k, l.code) ?: continue
                        val entry = l.entries[k]
                        out.append("  $k\t${l.code}\t${problem.label}\t${entry?.value.orEmpty().replace("\n", "\\n")}\t${c.sourceLanguage?.entries?.get(k)?.value.orEmpty().replace("\n", "\\n")}\t${l.file.path}:${entry?.line ?: l.line}\n")
                    }
                    if (k in unused) out.append("  $k\t-\tno code uses it\n")
                }
            }
            out.toString().trimEnd()
        },

        tool("rn_app_size", "Breaks down the size of a built app (APK, AAB, IPA, .app or .xcarchive) by category: code, native libraries, frameworks, JavaScript bundle, assets, resources. Without a path, the project's most recent build. Sizes in bytes, compressed and uncompressed, with the change since the platform's previous report.",
            str("path", "Path of the build; empty for the most recent one", "")) { project, args ->
            val path = args.string("path")
            val service = dev.dockside.release.ReleaseService.getInstance(project)
            val file = path.takeIf { it.isNotBlank() }?.let { File(it) } ?: service.builds().firstOrNull()
                ?: throw ToolError("No build found: pass the path of an APK, AAB, IPA, .app or .xcarchive.")
            if (!file.exists()) throw ToolError("$path does not exist.")
            val result = runCatching { service.analyzeSize(file) }.getOrElse { throw ToolError(it.message ?: "The build could not be read.") }
            val r = result.report
            val out = StringBuilder("${r.file.path}\t${r.kind.label}\tcompressed ${r.compressed}\tuncompressed ${r.raw}")
            r.download?.let { out.append("\tdownload about $it") }
            result.previous?.let { out.append("\tchange ${r.compressed - it.compressed} since ${it.file}") }
            r.facts.forEach { out.append("\n${it.first}: ${it.second}") }
            r.categories.forEach { c ->
                out.append("\n${c.name}\t${c.compressed}\t${c.raw}")
                c.items.take(10).forEach { out.append("\n  ${it.path}\t${it.compressed}\t${it.raw}") }
            }
            r.notes.forEach { out.append("\nNote: $it") }
            out.toString()
        },
    ) + DebugTools.all }
}
