package dev.dockside.mcp

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.mcp.McpCallLog
import dev.dockside.core.mcp.McpSession
import dev.dockside.core.mcp.McpTool
import dev.dockside.core.mcp.ToolArgs
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.mcp.ToolOutput
import dev.dockside.core.mcp.ToolParam
import dev.dockside.core.mcp.ToolHints
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceLeases
import dev.dockside.device.DeviceManager
import dev.dockside.device.DeviceSession
import dev.dockside.device.HardwareButton
import dev.dockside.device.DevicePlatform
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SessionStatus
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.InspectorService
import dev.dockside.logs.LogLevel
import dev.dockside.logs.LogService
import dev.dockside.network.NetworkService
import dev.dockside.network.line
import dev.dockside.network.initiatorText
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.recording.RecordingService
import dev.dockside.screen.ScreenPictures
import dev.dockside.screen.Alerts
import dev.dockside.screen.ScreenReader
import dev.dockside.secrets.Secrets
import dev.dockside.router.RouterService
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.settings.Appearance
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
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

/** A Dockside tool, run in a project. */
typealias DocksideTool = McpTool<DocksideContext>

/**
 * Dockside's tools for AI agents: see and drive the device, read the app's logs and network traffic,
 * inspect components and run the app. Coordinates are fractions (0..1) of the screen as displayed.
 *
 * One list for every way they are offered: Dockside's own MCP server (`DocksideMcpServer`, which
 * the `dockside-mcp` package connects Claude and other agents to) and the IDE's MCP server
 * (`DocksideMcpToolset`).
 */
object DocksideTools {
    /** Version of what the plugin and `dockside-mcp` say to each other; raised when that changes incompatibly. */
    const val PROTOCOL = 1

    /** What `initialize` says about the tools as a whole: Claude Code reads it before it searches its tools. */
    const val INSTRUCTIONS = "Dockside shows and drives the iOS Simulator or Android emulator of a React Native or Expo app " +
        "open in WebStorm or VS Code, and reads the running app: its logs, network traffic, components, state and storage. " +
        "WebStorm or VS Code must be open with the project.\n" +
        "- Pick a device with rn_list_devices and rn_select_device, then start the app with rn_run_app.\n" +
        "- rn_screen lists what is on the screen: each element with its label, its test ID (#id) and the point to tap. " +
        "rn_tap, rn_swipe, rn_type_text, rn_press_key, rn_press_button, rn_rotate and rn_navigate drive the device, wait for the screen to settle " +
        "and answer with what is on it, or only what changed since the screen you were last sent, so there is no need to look again after them. " +
        "Tap the point given, not one read off a picture. Positions are fractions (0 to 1) of the screen, from its top left.\n" +
        "- What takes longer than the screen settling, such as loading, is waited for with rn_await_element, rn_await_idle or rn_await_request, not by looking again.\n" +
        "- rn_alert answers a permission question or another alert by its button's label, in one call.\n" +
        "- Never ask for a password or type one as it is: rn_type_text takes {{secret:NAME}}, whose value the user keeps in .env.local or ~/.dockside/secrets.env. " +
        "Wherever that value shows in an answer you read its name, except in a picture, when it is shorter than ${Secrets.MIN_LENGTH} characters, or shorter than ${Secrets.LONG} and inside a longer word or number.\n" +
        "- One agent at a time drives a device. When another has it, a tool fails and says for how long; looking still works.\n" +
        "- rn_screenshot is for what has no label: colours, images, maps, charts. rn_sequence runs steps known in advance in one call.\n" +
        "- rn_flow_record keeps the steps you play as a Maestro test in the project; rn_flow_run plays one.\n" +
        "- rn_inspect_at names the components at a point and where they are defined. rn_logs, rn_network_requests, " +
        "rn_component_tree, rn_state and rn_timeline read the app.\n" +
        "- rn_more_tools describes the tools that are not listed: translations, app size, release checks, memory, push notifications, calls and texts, adding a photo or file to the device, the app's files, state history and whether the setup works.\n" +
        "- Some tools change the app's data or the project's files: rn_clear_app_data, rn_storage and rn_sqlite writes, rn_evaluate_js, " +
        "rn_state_jump, rn_component_edit, rn_app_command and rn_translations with a value."

    /**
     * What each tool may do, for the client (see [ToolHints]). Read-only means every mode leaves the
     * device, the app and the project as they were: rn_screenshot, rn_cpu_profile and rn_timeline's
     * report only add files to Dockside's own folders. A tool left out gets no hints, so clients
     * assume the worst of it.
     */
    private val HINTS: Map<String, ToolHints> = buildMap {
        val readOnly = ToolHints(readOnly = true, openWorld = false)
        listOf(
            "rn_list_devices", "rn_screen", "rn_screenshot", "rn_logs", "rn_network_requests", "rn_network_request_details",
            "rn_inspect_at", "rn_current_route", "rn_previews", "rn_component_tree", "rn_component_details",
            "rn_state", "rn_crashes", "rn_native_logs", "rn_app_tools", "rn_app_panel", "rn_timeline",
            "rn_cpu_profile", "rn_performance", "rn_memory", "rn_release_checks", "rn_device_clipboard",
            "rn_await_element", "rn_await_idle", "rn_await_request", "rn_more_tools", "rn_status", "rn_app_files",
        ).forEach { put(it, readOnly) }
        // Change the device or the app's screen, not data: safe, and the same call twice lands in the same place.
        val settles = ToolHints(readOnly = false, destructive = false, idempotent = true, openWorld = false)
        listOf(
            "rn_select_device", "rn_navigate", "rn_set_appearance", "rn_inspect_mode", "rn_preview_close",
            "rn_network_conditions", "rn_flavors", "rn_fold",
        ).forEach { put(it, settles) }
        val acts = ToolHints(readOnly = false, destructive = false, openWorld = false)
        listOf(
            "rn_tap", "rn_swipe", "rn_type_text", "rn_press_key", "rn_press_button", "rn_run_app", "rn_reload",
            "rn_preview_show", "rn_accessibility_audit", "rn_app_size", "rn_send_push", "rn_phone", "rn_send_file", "rn_record",
            "rn_network_release", "rn_rotate", "rn_alert",
        ).forEach { put(it, acts) }
        put("rn_network_resend", ToolHints(readOnly = false, destructive = false, openWorld = true))
        // Overwrite or delete what the app or the project holds.
        val writes = ToolHints(readOnly = false, destructive = true, openWorld = false)
        listOf(
            "rn_storage", "rn_sqlite", "rn_state_jump", "rn_component_edit", "rn_translations", "rn_device_settings",
            "rn_network_mocks", "rn_screen_compare", "rn_clear_app_data",
        ).forEach { put(it, writes) }
        // Run the app's own code, which may do anything, including reach the network. A sequence may run
        // any of the tools above as a step, so it takes the hints of the riskiest.
        // So does a flow, whose steps are not known from the call.
        listOf("rn_evaluate_js", "rn_app_command", "rn_sequence", "rn_flow_record", "rn_flow_run").forEach { put(it, ToolHints(readOnly = false, destructive = true, openWorld = true)) }
    }

    /** Offered up front, the way an agent sees and drives the device; the rest are found through tool search. */
    private val ALWAYS_LOAD = setOf("rn_list_devices", "rn_select_device", "rn_screen", "rn_await_element", "rn_screenshot", "rn_tap", "rn_swipe", "rn_type_text", "rn_press_key")

    /**
     * Seldom needed while working on an app, so left out of the list that every agent reads: `rn_more_tools`
     * describes them, `rn_sequence` runs them, and `dockside-mcp call` does for scripts.
     */
    private val UNLISTED = setOf("rn_translations", "rn_app_size", "rn_release_checks", "rn_memory", "rn_send_push", "rn_phone", "rn_send_file", "rn_fold", "rn_state_jump", "rn_inspect_mode", "rn_status", "rn_app_files")

    private fun hinted(tool: DocksideTool): DocksideTool {
        val hints = HINTS[tool.name] ?: return tool
        return tool.withHints(hints.copy(alwaysLoad = tool.name in ALWAYS_LOAD, unlisted = tool.name in UNLISTED))
    }

    /** What `rn_more_tools` answers: each unlisted tool with its arguments, and how to run one. */
    private fun moreTools(): String = buildString {
        appendLine("Run one as a step of rn_sequence: [{\"tool\": \"rn_app_size\", \"args\": {}}]")
        for (t in all.filter { it.hints.unlisted }) {
            append("\n${t.name}: ${t.description}")
            for (p in t.params) append("\n  ${p.name} (${p.type.json}${if (p.required) ", required" else ""})${p.description?.let { ": $it" }.orEmpty()}")
        }
    }

    fun find(name: String): DocksideTool? = all.firstOrNull { it.name == name }

    suspend fun call(ctx: DocksideContext, name: String, arguments: JsonObject): ToolOutput {
        val tool = find(name) ?: throw ToolError("Unknown tool $name.")
        return tool.call(ctx, arguments)
    }

    const val SEQUENCE_MAX_STEPS = 50
    const val SEQUENCE_MAX_WAIT_MS = 10_000
    /** How long a step that sets no wait_ms may take to settle before the next one runs. */
    const val SEQUENCE_SETTLE_MS = 1_000L
    /** The least time before the next step, also when the screen cannot be read: iOS Safari took an Enter sent 100 ms after typing before the text. */
    const val SEQUENCE_MIN_WAIT_MS = 300L
    /** Between two taps at the same point, so that they make a double tap. */
    private const val SEQUENCE_DOUBLE_TAP_MS = 80L

    /** [waitMs]: the pause asked for after it, null to wait until the screen settles. */
    private class Step(val tool: String, val args: JsonObject, val waitMs: Long?)

    private fun parseSteps(json: String): List<Step> {
        val array = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? kotlinx.serialization.json.JsonArray
            ?: throw ToolError("steps must be a JSON array of {\"tool\": ..., \"args\": {...}}.")
        if (array.isEmpty()) throw ToolError("steps is empty.")
        if (array.size > SEQUENCE_MAX_STEPS) throw ToolError("At most $SEQUENCE_MAX_STEPS steps in one sequence.")
        return array.mapIndexed { i, element ->
            val n = i + 1
            val step = element as? JsonObject ?: throw ToolError("Step $n is not an object.")
            val tool = (step["tool"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ToolError("Step $n has no tool.")
            if (tool == "rn_sequence") throw ToolError("Step $n: a sequence cannot run rn_sequence.")
            val found = find(tool) ?: throw ToolError("Step $n: unknown tool $tool.")
            val stepArgs = when (val a = step["args"]) {
                null, is JsonNull -> JsonObject(emptyMap())
                is JsonObject -> a
                else -> throw ToolError("Step $n: args must be an object.")
            }
            found.missing(stepArgs).takeIf { it.isNotEmpty() }?.let { throw ToolError("Step $n: $tool needs ${it.joinToString()}.") }
            val given = ToolArgs(stepArgs, found.params)
            given.invalid()?.let { throw ToolError("Step $n: $tool: $it") }
            try {
                found.params.filter { it.name in POSITIONS && it.type == ToolParam.Type.NUMBER }.forEach { fraction(given, it.name) }
            } catch (e: ToolError) {
                throw ToolError("Step $n: $tool: ${e.message}")
            }
            val wait = when (val w = step["wait_ms"]) {
                null, is JsonNull -> null
                // In range before it is made whole: -0.5 or 10000.5 is outside it, not 0 or 10000.
                is JsonPrimitive -> w.content.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..SEQUENCE_MAX_WAIT_MS.toDouble() }?.toLong()
                    ?: throw ToolError("Step $n: wait_ms must be a number from 0 to $SEQUENCE_MAX_WAIT_MS.")
                else -> throw ToolError("Step $n: wait_ms must be a number.")
            }
            Step(tool, stepArgs, wait)
        }
    }

    /** Checks every step before running any, so a typo in step 5 does not leave steps 1 to 4 done. */
    private suspend fun runSequence(ctx: DocksideContext, json: String, screenshot: Boolean, screen: Boolean): ToolOutput {
        val steps = parseSteps(json)
        val lines = mutableListOf<String>()
        var image: java.io.File? = null
        val drives = steps.any { !onlyLooks(it.tool) || it.tool in WAITS }
        for ((i, step) in steps.withIndex()) {
            val output = try {
                call(ctx, step.tool, withoutScreen(step))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lines += "${i + 1}. ${step.tool} failed: ${(e as? ToolError)?.message ?: e.message ?: e.javaClass.simpleName}"
                val left = steps.size - i - 1
                if (left > 0) lines += "Stopped: step${if (left > 1) "s ${i + 2} to ${steps.size}" else " ${steps.size}"} did not run."
                // Where it stopped is what the agent needs to go on.
                if (screen && drives) lines += ScreenReader.getInstance(ctx).describe()
                throw ToolError(lines.joinToString("\n"))
            }
            lines += "${i + 1}. ${step.tool}: ${output.text}"
            output.image?.let { image = it }
            pause(ctx, step, steps.getOrNull(i + 1))
        }
        if (screen && drives) lines += ScreenReader.getInstance(ctx).describe(atLeastMs = atLeastMs(steps.last().tool))
        if (screenshot) {
            try {
                val shot = call(ctx, "rn_screenshot", JsonObject(emptyMap()))
                lines += "Screenshot: ${shot.text}"
                image = shot.image
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The steps ran: their results are kept whatever went wrong with the picture.
                lines += "No screenshot: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return ToolOutput(lines.joinToString("\n"), image)
    }

    /** A step's arguments, without the screen after it unless it asks: the sequence tells it once, at its end. */
    private fun withoutScreen(step: Step): JsonObject =
        if (step.tool !in SHOWS_SCREEN || "screen" in step.args) step.args else JsonObject(step.args + ("screen" to JsonPrimitive(false)))

    /** Between [step] and [next]: the pause asked for, else until the screen has taken in what the step did. */
    private suspend fun pause(ctx: DocksideContext, step: Step, next: Step?) {
        when {
            step.waitMs != null -> delay(step.waitMs)
            // The screen told at the end waits for it to settle.
            next == null || HINTS[step.tool]?.readOnly == true -> {}
            // A wait looks for itself, and one for a request must not miss it.
            next.tool in WAITS -> {}
            step.tool == "rn_tap" && next.tool == "rn_tap" && listOf("x", "y").all { step.args[it] == next.args[it] } -> delay(SEQUENCE_DOUBLE_TAP_MS)
            else -> {
                val start = System.nanoTime()
                ScreenReader.getInstance(ctx).settled(SEQUENCE_SETTLE_MS, atLeastMs(step.tool))
                delay(SEQUENCE_MIN_WAIT_MS - (System.nanoTime() - start) / 1_000_000)
            }
        }
    }

    /** The tools that drive the device, or wait for its screen, and answer with what is on it afterwards. */
    private val SHOWS_SCREEN = setOf("rn_clear_app_data", "rn_tap", "rn_alert", "rn_swipe", "rn_type_text", "rn_press_key", "rn_press_button", "rn_rotate", "rn_navigate", "rn_await_element", "rn_await_idle", "rn_flow_record", "rn_flow_run")

    private val WAITS = setOf("rn_await_element", "rn_await_idle", "rn_await_request")

    /** Leaving an app or turning the device goes through screens that stand still for a moment. */
    private fun atLeastMs(tool: String): Long = if (tool == "rn_press_button" || tool == "rn_rotate") 800 else 0

    /** [tool] answering with the screen as well, unless `screen` is false. The action was done, so a screen that cannot be read is no failure. */
    private fun showingScreen(tool: DocksideTool): DocksideTool = if (tool.name !in SHOWS_SCREEN) tool else DocksideTool(
        tool.name, tool.description + " Answers with what is on the screen once it settles.",
        tool.params + bool("screen", "Answer with the screen afterwards (see rn_screen)", true),
    ) { ctx, args ->
        if (onlyLists(tool.name, args)) return@DocksideTool tool.run(ctx, args)
        val output = try {
            tool.run(ctx, args)
        } catch (e: WaitTools.NotMet) {
            throw if (args.boolean("screen")) ToolError(e.message + "\n" + ScreenReader.getInstance(ctx).describe(acted = false)) else e
        }
        val reads = HINTS[tool.name]?.readOnly == true
        if (!args.boolean("screen")) output.also { if (!reads) ScreenReader.getInstance(ctx).actedWithoutLooking() } else ToolOutput(output.text + "\n" + ScreenReader.getInstance(ctx).describe(atLeastMs = atLeastMs(tool.name), acted = !reads), output.image)
    }

    /** [tool] answering, and failing, with the names of secrets in place of their values, wherever these came from: logs, requests, storage, the screen. */
    private fun hidingSecrets(tool: DocksideTool): DocksideTool = DocksideTool(tool.name, tool.description, tool.params) { ctx, args ->
        try {
            tool.run(ctx, args).let { ToolOutput(Secrets.of(ctx).hide(it.text), it.image) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: throw e
            val hidden = Secrets.of(ctx).hide(message)
            throw if (hidden == message) e else ToolError(hidden)
        }
    }

    /** What changes nothing on the device or in the app, though it is not read-only: it edits the project's files, or keeps a report to compare with. */
    private val OFF_DEVICE = setOf("rn_translations", "rn_app_size")

    private fun onlyLooks(tool: String) = HINTS[tool]?.readOnly == true || tool in OFF_DEVICE

    /** A call that only tells which flows there are. */
    private fun onlyLists(tool: String, args: ToolArgs) = tool == "rn_flow_run" && args.string("name").isBlank() ||
        tool == "rn_alert" && args.string("button").isBlank() && args.string("action").isBlank()

    private val leases = DeviceLeases()

    private fun inUse(device: DeviceDescriptor, lease: DeviceLeases.Lease) = ToolError(
        "${device.name} is being used by another agent (${lease.name}). " +
            (lease.secondsLeft(System.currentTimeMillis())?.let { "It is free in $it s if that agent does nothing more" } ?: "It is running a tool there now") +
            ". You can still look: rn_screen, rn_logs and the other tools that only read work.")

    /**
     * [tool] for one agent at a time on a device: it takes the selected device, or fails when another agent has it.
     * Looking is free. `rn_select_device` takes the new device, and needs the old one to be free too, since it
     * would take the picture away from whoever uses it.
     */
    private fun leased(tool: DocksideTool): DocksideTool = if (onlyLooks(tool.name)) tool else DocksideTool(
        tool.name, tool.description, tool.params,
    ) { ctx, args ->
        // Steps that cannot be read are the sequence's to refuse.
        if (tool.name == "rn_sequence" && runCatching { parseSteps(args.string("steps")) }.getOrNull()?.all { onlyLooks(it.tool) } == true) return@DocksideTool tool.run(ctx, args)
        if (onlyLists(tool.name, args)) return@DocksideTool tool.run(ctx, args)
        val session = currentCoroutineContext()[McpSession]
        // Clients that do not say who they are cannot be told apart, so they share one name.
        val id = session?.id ?: "unnamed"
        val devices = DeviceManager.getInstance(ctx)
        val asked = if (tool.name == "rn_select_device") devices.find(args.string("id")) else null
        // Read after the search, which takes a while: the user may have selected one meanwhile.
        val current = devices.selected.value
        val target = if (tool.name == "rn_select_device") asked else current
        // Both at once, so that nobody takes the old one while this one still shows it.
        val taken = listOfNotNull(target, current).distinctBy { it.id }
        val hold = try {
            leases.begin(taken.map { it.id }, id, session?.client ?: "one that did not give its name")
        } catch (e: DeviceLeases.InUse) {
            throw inUse(taken.first { it.id == e.device }, e.lease)
        }
        // A sequence that this is a step of.
        val around = currentCoroutineContext()[DeviceLeases.Key]
        var free = emptySet<String>()
        try {
            withContext(hold) { tool.run(ctx, args) }.also {
                // Gone on to another device: the old one is free, and the sequence goes on with the new one. Not when that failed.
                if (current != null && target != null && current.id != target.id) free = setOf(current.id)
                if (target != null && tool.name == "rn_select_device") around?.moveTo(target.id)
            }
        } finally {
            hold.end(free)
        }
    }

    /**
     * [tool] with the app's logs and requests being recorded from the first call on. The IDE makes what records
     * them when a panel shows it, and an agent that asks what an action sent would find that nobody had looked.
     */
    private fun recording(tool: DocksideTool): DocksideTool = DocksideTool(tool.name, tool.description, tool.params) { ctx, args ->
        LogService.getInstance(ctx)
        NetworkService.getInstance(ctx)
        tool.run(ctx, args)
    }

    /** Where every call is written, in the IDE's log folder (WebStorm) or the extension's (VS Code). */
    val callLog: McpCallLog by lazy { McpCallLog(java.io.File(dev.dockside.core.host.Dockside.host.logDir, McpCallLog.FILE_NAME)) }

    /** [tool] writing each call to [callLog], whichever MCP server called it. */
    private fun logged(tool: DocksideTool): DocksideTool = DocksideTool(
        tool.name, tool.description, tool.params,
        refused = { ctx, arguments, e -> callLog.write(ctx.name, tool.name, Secrets.of(ctx).hide(arguments) as JsonObject, 0, e.message) },
    ) { ctx, args ->
        val start = System.nanoTime()
        val given = Secrets.of(ctx).hide(args.values) as JsonObject
        fun log(error: String?) = callLog.write(ctx.name, tool.name, given, (System.nanoTime() - start) / 1_000_000, error)
        try {
            tool.run(ctx, args).also { log(null) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            log("cancelled"); throw e
        } catch (e: Exception) {
            log(e.message ?: e.javaClass.simpleName); throw e
        }
    }

    /** The parameters that hold a screen position, in every tool that takes one. */
    private val POSITIONS = setOf("x", "y", "fromX", "fromY", "toX", "toY")

    /** A screen position as a fraction, refusing pixels and points rather than pressing an edge. */
    internal fun fraction(args: ToolArgs, name: String): Double {
        val value = args.double(name)
        if (value.isNaN() || value < 0.0 || value > 1.0) throw ToolError(
            "$name is $value, but positions are fractions of the screen from 0 to 1 (0.5 is the middle), not pixels. " +
                "Divide by the screenshot's width or height.")
        return value
    }

    internal fun tool(name: String, description: String, vararg params: ToolParam, run: suspend (DocksideContext, ToolArgs) -> String) =
        DocksideTool(name, description, params.toList()) { ctx, args -> ToolOutput(run(ctx, args)) }

    internal fun str(name: String, description: String? = null, default: String? = null) = ToolParam(name, ToolParam.Type.STRING, description, default)
    internal fun num(name: String, description: String? = null, default: Double? = null) = ToolParam(name, ToolParam.Type.NUMBER, description, default)
    internal fun int(name: String, description: String? = null, default: Int? = null) = ToolParam(name, ToolParam.Type.INTEGER, description, default)
    internal fun bool(name: String, description: String? = null, default: Boolean? = null) = ToolParam(name, ToolParam.Type.BOOLEAN, description, default)

    internal fun requireSession(ctx: DocksideContext) =
        DeviceManager.getInstance(ctx).session.value?.takeIf { it.status.value is SessionStatus.Streaming }
            ?: throw ToolError("No device is streaming. Select a device in the Dockside view or call rn_select_device.")

    /** The session of a device that takes input: one shown without its helper is only looked at, and would swallow a tap. */
    internal fun requireInput(ctx: DocksideContext) = requireSession(ctx).also {
        if (!it.capabilities.interactive) throw ToolError("${it.device.name} is shown view only: Dockside cannot tap or type on it.")
    }

    /**
     * A finger down for [ms], then [pressed], which must be quick, while it still is. It goes up whatever happens. Another
     * device may be shown by the time it is its turn: [check] may refuse the one it is about to press.
     */
    private suspend fun tap(ctx: DocksideContext, point: TouchPoint, ms: Long = TAP_MS, held: Boolean = false,
        check: (DeviceSession) -> Unit = {}, pressed: (DeviceSession) -> Unit = {}) = DeviceManager.getInstance(ctx).finger.withLock {
        val session = requireInput(ctx).also(check)
        val timeline = dev.dockside.timeline.TimelineService.getInstance(ctx)
        try {
            TouchEvent(TouchPhase.DOWN, listOf(point)).also { session.touch(it); timeline.onTouch(it, "agent") }
            delay(ms)
            pressed(session)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                TouchEvent(TouchPhase.UP, listOf(point), held = held).also { session.touch(it); timeline.onTouch(it, "agent") }
            }
        }
    }

    private fun pictureAt(file: java.io.File): ToolOutput {
        val image = javax.imageio.ImageIO.read(file)
        return ToolOutput("${file.absolutePath} (${image.width}x${image.height})", file)
    }

    internal fun requireApp(ctx: DocksideContext) {
        if (RuntimeBridge.getInstance(ctx).client == null) throw ToolError("The app is not connected. Run it first.")
    }

    private suspend fun compareScreen(ctx: DocksideContext, args: ToolArgs): ToolOutput {
        val name = args.string("name").trim().ifEmpty { throw ToolError("Give a name.") }
        requireSession(ctx)
        val pictures = ScreenPictures.getInstance(ctx)
        // An action done just before is still changing the screen.
        ScreenReader.getInstance(ctx).settled()
        try {
            if (args.boolean("save")) {
                val (file, replaced) = pictures.save(name)
                return ToolOutput("${if (replaced) "Replaced" else "Saved"} ${file.path}. Compare the screen with it by calling this with name $name.")
            }
            val result = pictures.compare(name)
            val still = (if (result.bar > 0.0) " The status bar, the top ${percent(result.bar)}, was left out." else "") +
                if (result.moving > 0.0) " ${percent(result.moving)} of the screen moves by itself and was left out." else ""
            val texts = result.texts?.joinToString("\n  ").orEmpty()
            val unknown = "The texts are not known for both, so only the pictures were compared."
            if (result.regions.isEmpty()) return ToolOutput(if (texts.isEmpty()) "The same as $name.$still" + (if (result.texts == null) " $unknown" else "") else
                "Looks the same as $name, but what the platform tells of it, such as to a screen reader, changed (positions are the middle, as fractions of the screen):\n  $texts" + if (still.isEmpty()) "" else "\n${still.trim()}")
            // The agent may open it, so it stays; the next comparison with the same picture replaces it.
            val file = ScreenPictures.resultOf(result.saved)
            javax.imageio.ImageIO.write(result.marked, "png", file)
            return ToolOutput(buildString {
                if (texts.isNotEmpty()) append("Compared with $name (positions are the middle, as fractions of the screen):\n  $texts\n")
                if (result.texts == null) append("$unknown\n")
                append("${percent(result.share)} of the screen differs from $name, in ${result.regions.size} place${if (result.regions.size == 1) "" else "s"} (middle and size, as fractions of the screen):")
                for (r in result.regions.take(MAX_REGIONS)) append("\n  at ${three(r.x + r.width / 2)},${three(r.y + r.height / 2)} size ${three(r.width)}x${three(r.height)}")
                if (result.regions.size > MAX_REGIONS) append("\n  and ${result.regions.size - MAX_REGIONS} smaller")
                if (still.isNotEmpty()) append("\n${still.trim()}")
                append("\nOutlined: ${file.path}. Before: ${result.saved.path}")
            }, file)
        } catch (e: ScreenPictures.Unusable) {
            throw ToolError(e.message.orEmpty())
        }
    }

    private const val MAX_REGIONS = 8
    private const val MAX_TIMES = 100
    private const val KEY_GAP_MS = 30L
    private const val TAP_MS = 60L
    /** Long enough for a pressed style to be drawn, and shorter than a long press. */
    private const val PRESSED_MS = 300L
    private const val MAX_HOLD_MS = 3_000
    private fun three(value: Double) = String.format(java.util.Locale.ROOT, "%.3f", value)
    private fun percent(share: Double) = if (share < 0.0001) "Under 0.01 %" else String.format(java.util.Locale.ROOT, "%.2f %%", share * 100)

    /** Lazy: [DebugTools] uses this object's helpers while it is built. */
    val all: List<DocksideTool> by lazy { (listOf(
        tool("rn_list_devices", "Lists iOS simulators, Android emulators and connected physical iPhones, iPads and Android phones, marking running (or connected) ones and the selected one.") { ctx, _ ->
            val manager = DeviceManager.getInstance(ctx)
            manager.refresh().join()
            val selected = manager.selected.value?.id
            val me = currentCoroutineContext()[McpSession]?.id ?: "unnamed"
            val list = manager.devices.value.joinToString("\n") { d ->
                // Also one that is still booting.
                val other = leases.heldByOther(d.id, me)
                "${d.id}\t${d.name}\t${d.osVersion}\t${if (d.running) "running" else "off"}${if (d.id == selected) "\tselected" else ""}${other?.let { "\tused by another agent (${it.name})" }.orEmpty()}"
            }.ifEmpty { "No devices found." }
            // A platform that could not be listed says why (its devices are missing above).
            val problems = manager.problems.value
            if (problems.isEmpty()) list else list + "\n\nProblems:\n" + problems.joinToString("\n")
        },

        tool("rn_select_device", "Selects a device (booting it if needed) and shows it in the Dockside view.",
            str("id", "Device id from rn_list_devices (simulator UDID or AVD name)")) { ctx, args ->
            val id = args.string("id")
            val manager = DeviceManager.getInstance(ctx)
            val device = manager.find(id) ?: throw ToolError("Unknown device $id")
            when (val status = manager.show(device, 5.minutes)) {
                is SessionStatus.Streaming -> "Selected ${device.label}."
                is SessionStatus.Failed -> throw ToolError("Could not show ${device.label}: ${status.message}")
                else -> "Selected ${device.label}, but it is not streaming yet."
            }
        },

        tool("rn_screen", "Lists what is on the device's screen, one element a line: its role, label, test ID (#id), value and state, the point to tap (\"at x,y\", fractions of the screen) and its size. " +
            "Covers any app, native views and system alerts. The tools that drive the device answer with this themselves.") { ctx, _ ->
            requireSession(ctx)
            ScreenReader.getInstance(ctx).describe(whole = true, acted = false)
        },

        DocksideTool("rn_screenshot", "Saves a PNG screenshot of the device screen and returns its path (open the file to see it).", emptyList()) { ctx, _ ->
            requireSession(ctx)
            pictureAt(RecordingService.getInstance(ctx).screenshot())
        },

        DocksideTool("rn_screen_compare", "Compares the device's screen with a picture of it saved earlier under a name, and says which texts changed, moved, appeared or went, and which parts look different, with a picture that outlines them. Save one before you change something, to see that nothing else moved. " +
            "The status bar's clock and battery, and what moves by itself, are left out. Pictures are kept in the project (.dockside/screens), one set per device.",
            listOf(str("name", "What the picture is called, such as the screen's name"), bool("save", "Save the screen under this name instead, replacing the one before", false))) { ctx, args -> compareScreen(ctx, args) },

        DocksideTool("rn_tap", "Taps the device screen at a point given as fractions of its width and height. With hold_ms, keeps the finger down that long, such as 600 for a long press. With screenshot, takes a picture just before the finger goes up, to see how a control looks while it is pressed.",
            listOf(num("x", "0 = left edge, 1 = right edge"), num("y", "0 = top edge, 1 = bottom edge"),
                int("hold_ms", "How long the finger stays down, 0 to 3000. React Native takes 500 or more for a long press", 0), bool("screenshot", "Also take a picture while the finger is down (after 300 ms without hold_ms). Not on a device driven through adb, such as a phone", false))) { ctx, args ->
            val x = fraction(args, "x")
            val y = fraction(args, "y")
            val hold = args.int("hold_ms")
            if (hold !in 0..MAX_HOLD_MS) throw ToolError("hold_ms must be from 0 to $MAX_HOLD_MS.")
            val picture = args.boolean("screenshot")
            var shot: ToolOutput? = null
            var failed: String? = null
            val ms = if (hold > 0) hold.toLong() else if (picture) PRESSED_MS else TAP_MS
            if (picture) RecordingService.getInstance(ctx).Moment().use { moment ->
                tap(ctx, TouchPoint(x, y), ms, held = hold > 0, check = {
                    if (it is dev.dockside.device.android.AdbSession) throw ToolError("${it.device.name} is driven through adb, which sends a press once it is over: no picture can be taken during it. Nothing was tapped.")
                }) { moment.take(it) }
                try {
                    shot = pictureAt(moment.save())
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // It is tapped all the same.
                    failed = e.message ?: e.javaClass.simpleName
                }
            } else tap(ctx, TouchPoint(x, y), ms, held = hold > 0)
            val done = if (hold > 0) "Held ($x, $y) for $hold ms." else "Tapped ($x, $y)."
            ToolOutput(done + shot?.let { " While pressed: ${it.text}" }.orEmpty() + failed?.let { " No picture: $it" }.orEmpty(), shot?.image)
        },

        tool("rn_alert", "Answers the alert that is open: a permission question or another alert of the system, or the app's own. Press a button by its label, or accept or dismiss one whose buttons the device tells apart (Android's, most permission questions, one with a single button). " +
            "Waits for the alert to appear. With neither, reads the alert that is open now.",
            str("button", "The label of the button to press, or a part that only one has", ""),
            str("action", "accept or dismiss, instead of a label", ""),
            int("timeout_ms", "With button or action: how long to wait for the alert, 0 to ${WaitTools.MAX_TIMEOUT_MS}", 3_000)) { ctx, args ->
            val button = args.string("button").trim()
            val action = args.string("action").trim().lowercase()
            if (button.isNotEmpty() && action.isNotEmpty()) throw ToolError("Give button or action, not both.")
            if (action !in setOf("", "accept", "dismiss")) throw ToolError("Unknown action $action: use accept or dismiss.")
            val timeout = WaitTools.timeout(args)
            requireSession(ctx)
            val alerts = Alerts(ctx) { tap(ctx, it) }
            try {
                if (button.isEmpty() && action.isEmpty()) return@tool alerts.open()?.let { "The alert: $it" } ?: "No alert is open."
                requireInput(ctx)
                alerts.answer(if (button.isNotEmpty()) Alerts.Answer.Button(button) else Alerts.Answer.Accept(action == "accept"), timeout)
            } catch (e: Alerts.Unanswered) {
                throw ToolError(e.message.orEmpty())
            }
        },

        tool("rn_swipe", "Swipes between two points (fractions of the screen). Swipe up (fromY > toY) to scroll content down.",
            num("fromX"), num("fromY"), num("toX"), num("toY"), int("durationMs", "Duration in milliseconds", 300)) { ctx, args ->
            val fromX = fraction(args, "fromX"); val fromY = fraction(args, "fromY")
            val toX = fraction(args, "toX"); val toY = fraction(args, "toY")
            val steps = (args.int("durationMs") / 16).coerceIn(4, 120)
            val timeline = dev.dockside.timeline.TimelineService.getInstance(ctx)
            DeviceManager.getInstance(ctx).finger.withLock {
                val session = requireInput(ctx)
                TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(fromX, fromY))).also { session.touch(it); timeline.onTouch(it, "agent") }
                for (i in 1..steps) {
                    delay(16)
                    val t = i.toDouble() / steps
                    session.touch(TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(fromX + (toX - fromX) * t, fromY + (toY - fromY) * t))))
                }
                TouchEvent(TouchPhase.UP, listOf(TouchPoint(toX, toY))).also { session.touch(it); timeline.onTouch(it, "agent") }
            }
            "Swiped."
        },

        tool("rn_type_text", "Types text into the focused field. Use rn_press_key for Enter, Backspace, arrows. For a password or another secret write {{secret:NAME}}: Dockside types its value and shows you only the name (one shorter than ${Secrets.MIN_LENGTH} characters may still show, and one shorter than ${Secrets.LONG} inside a longer word or number); an unknown name answers with those there are.", str("text", "The text; may be empty with clear, to only empty the field"),
            bool("clear", "Empty the field first, instead of typing where its cursor is", false)) { ctx, args ->
            val text = args.string("text")
            val clear = args.boolean("clear")
            val session = requireInput(ctx)
            // An unknown secret is refused before the field is emptied.
            val filled = Secrets.of(ctx).fill(text)
            val timeline = dev.dockside.timeline.TimelineService.getInstance(ctx)
            val cleared = if (!clear) "" else {
                val most = try { session.clearField(filled) } catch (e: UnsupportedOperationException) { throw ToolError(e.message.orEmpty()) }
                timeline.note(dev.dockside.timeline.Lane.INPUT, "Cleared the field", "agent")
                "Cleared the field" + most?.let { " (up to $it characters on each side of the cursor: this Android cannot select them all)" }.orEmpty() + "."
            }
            if (clear && text.isEmpty()) return@tool cleared
            if (!clear) session.key(KeyInput.Text(filled))
            // The timeline and the answer keep the name of a secret, not its value or its length.
            timeline.onKey(KeyInput.Text(text), "agent")
            (if (clear) "$cleared " else "") + if (Secrets.hasPlaceholder(text)) "Typed $text." else "Typed ${text.length} characters."
        },

        tool("rn_press_key", "Presses a special key: Enter, Escape, Backspace, Tab, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight.", str("key"), int("times", "How often, 1 to $MAX_TIMES", 1)) { ctx, args ->
            val key = args.string("key")
            val special = SpecialKey.entries.firstOrNull { it.domKey.equals(key, ignoreCase = true) } ?: throw ToolError("Unknown key $key")
            val times = args.int("times")
            if (times !in 1..MAX_TIMES) throw ToolError("times must be from 1 to $MAX_TIMES.")
            val session = requireInput(ctx)
            repeat(times) {
                if (it > 0) delay(KEY_GAP_MS)
                session.key(KeyInput.Special(special))
                dev.dockside.timeline.TimelineService.getInstance(ctx).onKey(KeyInput.Special(special), "agent")
            }
            if (times == 1) "Pressed $key." else "Pressed $key $times times."
        },

        tool("rn_press_button", "Presses a hardware button: home, back (Android), app_switch (Android), lock, volume_up, volume_down.", str("button")) { ctx, args ->
            val button = args.string("button")
            val hardware = HardwareButton.entries.firstOrNull { it.name.equals(button, ignoreCase = true) } ?: throw ToolError("Unknown button $button")
            val session = requireSession(ctx)
            if (hardware !in session.capabilities.buttons) throw ToolError("$button is not available on this device.")
            session.button(hardware)
            dev.dockside.timeline.TimelineService.getInstance(ctx).note(dev.dockside.timeline.Lane.INPUT, "Button $button", "agent")
            "Pressed $button."
        },

        tool("rn_fold", "Folds or unfolds a foldable iPhone simulator (iPhone Duo): it then shows its outer or its inner screen, of another size. rn_screen and taps are about the one shown. A hinge stopped half way may keep the screen it had.",
            str("to", "closed, half_open, open, or the angle of the hinge from 0 (closed) to 180 (open)")) { ctx, args ->
            val session = requireSession(ctx)
            val to = args.string("to").trim()
            val angle = when (to.lowercase().replace('-', '_').replace(' ', '_')) {
                "closed" -> 0
                "half_open" -> 90
                "open" -> 180
                else -> to.toIntOrNull()?.takeIf { it in 0..180 } ?: throw ToolError("Unknown fold $to: use closed, half_open, open, or an angle from 0 to 180.")
            }
            if (!session.foldable) throw ToolError("${session.device.name} does not fold.")
            try {
                val devices = DeviceManager.getInstance(ctx)
                // Not while another agent's tap or swipe is under way: it would end on the other screen.
                devices.finger.withLock { devices.fold(session, angle).await() }
            } catch (e: IllegalStateException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw ToolError("Could not fold ${session.device.name}: ${e.message}")
            }
            dev.dockside.timeline.TimelineService.getInstance(ctx).note(dev.dockside.timeline.Lane.INPUT, "Fold to $angle°", "agent")
            "The hinge of ${session.device.name} is at $angle°. It shows its ${if (session.unfolded.value == true) "inner" else "outer"} screen."
        },

        tool("rn_rotate", "Rotates the device: to portrait, landscape_left, landscape_right or portrait_upside_down, or a quarter turn clockwise from where it is when orientation is empty. Returns the orientation it is in now.",
            str("orientation", "portrait, landscape_left, landscape_right or portrait_upside_down; empty for a quarter turn", "")) { ctx, args ->
            val session = requireSession(ctx)
            if (!session.capabilities.rotation) throw ToolError("${session.device.name} cannot be rotated.")
            val devices = DeviceManager.getInstance(ctx)
            val asked = args.string("orientation").trim()
            val exact = if (asked.isEmpty()) null
                else Orientation.entries.firstOrNull { it.name.equals(asked.replace(' ', '_').replace('-', '_'), ignoreCase = true) }
                    ?: throw ToolError("Unknown orientation $asked: use portrait, landscape_left, landscape_right or portrait_upside_down.")
            // Answer once the device has turned, or say why it did not.
            val target = try {
                kotlinx.coroutines.withTimeout(15_000) { devices.turn { exact ?: it.next() }.await() }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw ToolError("${session.device.name} did not finish rotating in 15 s.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ToolError("Could not rotate ${session.device.name}: ${e.message ?: e::class.simpleName}")
            }
            dev.dockside.timeline.TimelineService.getInstance(ctx).note(dev.dockside.timeline.Lane.INPUT, "Rotate to ${target.name.lowercase()}", "agent")
            "Rotated to ${target.name.lowercase()}."
        },

        DocksideTool("rn_sequence", "Runs several tools in one call, in order, for steps known in advance (tap, type, press Enter, swipe to scroll). " +
            "Stops at the first step that fails and says which; the steps after it do not run. Returns each step's result and what is on the screen at the end.",
            listOf(
                str("steps", "JSON array of steps, each {\"tool\": \"rn_tap\", \"args\": {\"x\": 0.5, \"y\": 0.4}, \"wait_ms\": 500}; args is optional; wait_ms is a fixed pause after the step, 0 to $SEQUENCE_MAX_WAIT_MS. Without it the next step runs once the screen settles, within about a second; two taps at the same point make a double tap"),
                bool("screenshot", "Also take a screenshot after the last step", false),
                bool("screen", "Answer with the screen at the end (see rn_screen)", true),
            )) { ctx, args -> runSequence(ctx, args.string("steps"), args.boolean("screenshot"), args.boolean("screen")) },

        tool("rn_run_app", "Builds (only when native code changed), installs and launches the app on the selected device, and waits for it. For an app with flavours (see rn_flavors), runs the chosen one, or the one given.",
            bool("rebuild", "Force a native rebuild", false),
            str("flavor", "Flavour to run (a name from rn_flavors, e.g. int); empty for the one chosen in the IDE", ""),
            str("arguments", "JSON object of what to start the app with, such as {\"skipOnboarding\": true, \"user\": \"ada\"}; kept when it is restarted, until the next run. iOS gets them as -name value, Android as extras of its intent: the app has to read them. A text may hold {{secret:NAME}}, whose value answers hide unless it is shorter than 4 characters (6 inside a longer word or number)", "")) { ctx, args ->
            val arguments = try {
                dev.dockside.project.LaunchArguments.parse(args.string("arguments")).map { Secrets.of(ctx).fill(it) }
            } catch (e: IllegalArgumentException) {
                throw ToolError(e.message.orEmpty())
            }
            val flavor = args.string("flavor")
            if (flavor.isNotBlank()) {
                try {
                    dev.dockside.project.FlavorService.getInstance(ctx).choose(flavor)
                } catch (e: IllegalArgumentException) {
                    throw ToolError(e.message ?: "Unknown flavour $flavor")
                }
            }
            val runner = AppRunner.getInstance(ctx)
            runner.run(forceRebuild = args.boolean("rebuild"), arguments = arguments).join()
            when (val state = runner.state.value) {
                is RunState.Launched -> {
                    // Return once the app's JavaScript is reachable, so logs/inspection work right away.
                    val bridge = RuntimeBridge.getInstance(ctx)
                    val connected = withTimeoutOrNull(45_000) {
                        while (bridge.state.value !is dev.dockside.runtime.BridgeState.Connected) delay(250)
                        true
                    } == true
                    "Launched ${state.appId} on ${state.device.label}${arguments.values.keys.joinToString().let { if (it.isEmpty()) "" else " with $it" }}." +
                        (if (connected) " The app is connected." else " The app has not connected to the IDE yet.") +
                        (if (arguments.values.isEmpty() || !runner.startedByBuild) "" else " Its build started it once before, without them." +
                            if (dev.dockside.device.ios.Devicectl.isPhysical(state.device)) "" else " If its first start matters, call rn_clear_app_data: it starts again as new, with them.")
                }
                is RunState.Failed -> throw ToolError("${state.message}\n${runner.lastBuildOutput.takeLast(3000)}")
                else -> state.toString()
            }
        },

        tool("rn_clear_app_data", "Empties what the app stored on a simulator or an Android device (not on an iPhone or iPad) and starts it again, as if just installed: files, preferences, databases and caches, and on Android its permissions too. Quicker than installing it again. On a simulator what it shares with other apps (app groups) stays, and so does the keychain unless keychain is true: a sign-in kept there survives.",
            bool("keychain", "On a simulator, also empty the keychain, where sign-in tokens outlive the app. It is that of all its apps: they are signed out too", false)) { ctx, args ->
            val device = requireInput(ctx).device
            val runner = AppRunner.getInstance(ctx)
            val launched = runner.state.value as? RunState.Launched
            val app = launched?.appId?.takeIf { launched.device.id == device.id } ?: throw ToolError("Dockside has not run the app on ${device.name} yet: call rn_run_app first.")
            val keychain = args.boolean("keychain")
            val bridge = RuntimeBridge.getInstance(ctx)
            val before = bridge.state.value
            val problem = try {
                dev.dockside.project.AppData.clear(ctx, device, app, keychain)
            } catch (e: dev.dockside.project.AppData.NotCleared) {
                throw ToolError(e.message.orEmpty())
            }
            val kept = if (device.platform != DevicePlatform.IOS) "" else if (keychain) " The simulator's keychain was emptied, for all its apps." else " What it keeps in the keychain was left."
            val started = runner.relaunch()
            // Said once the app runs again: its data is gone all the same.
            if (problem != null) throw ToolError("The data of $app was cleared, but the keychain was not: $problem" + if (started) " The app was started again." else "")
            if (!started) return@tool "Cleared the data of $app.$kept It is not running: the bundler is not. Call rn_run_app."
            // Not the connection of the app that was quit, which may not have ended yet.
            val connected = withTimeoutOrNull(45_000) { bridge.state.first { it is dev.dockside.runtime.BridgeState.Connected && it !== before }; true } == true
            "Cleared the data of $app and started it again.$kept" + if (connected) " The app is connected." else " The app has not connected yet."
        },

        tool("rn_more_tools", "Describes the tools that are not listed, with their arguments: the app's translations, the size of a build, checks before a store release, memory, push notifications, calls and texts on an Android emulator, going back in the state's history, Inspect Element, and whether the setup works.") { _, _ -> moreTools() },

        tool("rn_flavors", "The app's flavours (environments such as int / qua / prd, declared in app.config.ts through process.env, package.json scripts, .env.<name> files or eas.json profiles): each with its variables, the default and the one Run App uses. Give select to choose the flavour for the next runs.",
            str("select", "Flavour to choose for the next runs; empty to only list them", "")) { ctx, args ->
            val select = args.string("select")
            val service = dev.dockside.project.FlavorService.getInstance(ctx)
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

        tool("rn_reload", "Reloads the app's JavaScript.") { ctx, _ ->
            AppRunner.getInstance(ctx).reload().join()
            "Reload requested."
        },

        tool("rn_logs", "Returns recent JavaScript console output and uncaught errors, with source locations.",
            str("level", "Minimum level: debug, log, info, warn, error", "log"),
            int("limit", "Maximum number of entries, newest last", 100)) { ctx, args ->
            val level = args.string("level")
            val minimum = LogLevel.entries.firstOrNull { it.name.equals(level, ignoreCase = true) } ?: LogLevel.LOG
            val entries = LogService.getInstance(ctx).snapshot().filter { it.level >= minimum }.takeLast(args.int("limit").coerceIn(1, 1000))
            entries.joinToString("\n") { e ->
                val where = e.location?.let { " (${it.file}:${it.line})" }.orEmpty()
                "[${e.level}] ${e.text}$where"
            }.ifEmpty { "No log entries." }
        },

        tool("rn_network_requests", "Lists recent network requests made by the app, with the line of the project's code that made each one when known. GraphQL requests also give their operations, and the errors their response carried.",
            int("limit", "Maximum number, newest last", 50)) { ctx, args ->
            NetworkService.getInstance(ctx).all().takeLast(args.int("limit").coerceIn(1, 500)).joinToString("\n") { it.line(ctx.root) }.ifEmpty { "No requests." }
        },

        tool("rn_network_request_details", "Headers and bodies of one request from rn_network_requests, the JavaScript call stack that made it (file:line) when known, and the request as a cURL command. Send it again, changed or not, with rn_network_resend.", str("id")) { ctx, args ->
            val id = args.string("id")
            val service = NetworkService.getInstance(ctx)
            val r = service.all().firstOrNull { it.id == id } ?: throw ToolError("Unknown request $id")
            val body = service.loadBody(r)
            buildString {
                appendLine("${r.method} ${r.url}")
                appendLine("Status: ${r.status ?: "-"} ${r.statusText} ${r.error.orEmpty()}")
                r.initiatorText(ctx.root)?.let { appendLine("Initiator (innermost first):\n$it") }
                r.graphql.forEach { op -> appendLine("GraphQL: ${op.label}" + (op.variables?.let { " variables $it" } ?: "")) }
                r.graphqlErrors?.let { appendLine("GraphQL errors: $it") }
                appendLine("Request headers: ${r.requestHeaders}")
                r.requestBody?.let { appendLine("Request body: ${Secrets.of(ctx).hideAndCut(it, 20_000)}") }
                appendLine("Response headers: ${r.responseHeaders}")
                appendLine("Response body: ${body?.let { Secrets.of(ctx).hideAndCut(it, 50_000) } ?: "(not available)"}")
                if (!r.isWebSocket) appendLine("cURL:\n${dev.dockside.network.RequestReplay.curl(r)}")
            }
        },

        tool("rn_inspect_at", "Finds the React components at a point of the screen (fractions) and where they are defined in the source. Over native UI (an alert, a native menu or sheet), names the native element and what opened it.",
            num("x"), num("y")) { ctx, args ->
            val inspector = InspectorService.getInstance(ctx)
            val inspection = inspector.inspectAt(TouchPoint(fraction(args, "x"), fraction(args, "y")))
                ?: throw ToolError("No React component found. Is the app running in development mode?")
            if (inspector.mode.value) inspector.shown.value = inspection.highlight
            buildString {
                if (inspection.native) appendLine("Native UI drawn over the app (no React view). Then what opened it, if known:")
                inspection.highlight?.let { appendLine("Bounds (fractions): x=%.3f y=%.3f w=%.3f h=%.3f".format(java.util.Locale.ROOT, it.x, it.y, it.width, it.height)) }
                inspection.components.take(15).forEach { c ->
                    appendLine("${c.name}${c.location?.let { "  ${it.file}:${it.line}" }.orEmpty()}")
                }
            }
        },

        tool("rn_inspect_mode", "Switches Inspect Element on the device panel on or off. While on, the user's pointer inspects components instead of touching the device, and rn_inspect_at outlines what it found.",
            bool("on", "true to switch it on, false to switch it off")) { ctx, args ->
            val on = args.boolean("on")
            InspectorService.getInstance(ctx).setMode(on)
            if (on) "Inspect Element is on." else "Inspect Element is off."
        },

        tool("rn_current_route", "The app's current navigation route and the known routes.") { ctx, _ ->
            val router = RouterService.getInstance(ctx)
            router.refresh()
            delay(500)
            "Current: ${router.current.value?.display ?: "unknown"}\nRoutes: ${router.routes.value.joinToString(", ")}"
        },

        tool("rn_navigate", "Navigates the app: a path like /settings (Expo Router), route names separated by /, or a full deep link URL.", str("target")) { ctx, args ->
            val target = args.string("target")
            RouterService.getInstance(ctx).open(target)
            "Navigating to $target."
        },

        tool("rn_set_appearance", "Switches the device between light and dark mode.", str("appearance", "light or dark")) { ctx, args ->
            val appearance = args.string("appearance")
            val value = Appearance.entries.firstOrNull { it.name.equals(appearance, ignoreCase = true) } ?: throw ToolError("Use light or dark.")
            DeviceSettingsService.getInstance(ctx).setAppearance(value)
            "Appearance set to $appearance."
        },

        tool("rn_evaluate_js", "Evaluates a JavaScript expression in the running app (development builds) and returns its JSON value.", str("expression")) { ctx, args ->
            requireApp(ctx)
            runCatching { RuntimeBridge.getInstance(ctx).evaluate(args.string("expression"))?.toString() ?: "undefined" }
                .getOrElse { throw ToolError("Evaluation failed: ${it.message}") }
        },

        tool("rn_accessibility_audit", "Audits the app's accessibility (EN 301 549 / WCAG) and returns the result as JSON (or JUnit XML for CI). scope: screen (the screen shown), full (also text size, dark mode, landscape, motion, Reduce Motion; takes about a minute) or all (every route). With a saved baseline, issues are marked new or open and fixed ones are listed.",
            str("scope", "screen, full or all", "screen"), str("format", "json or junit", "json")) { ctx, args ->
            requireApp(ctx)
            val a11y = dev.dockside.a11y.AccessibilityService.getInstance(ctx)
            val result = when (args.string("scope").lowercase()) {
                "screen" -> a11y.audit()
                "full" -> a11y.fullAudit()
                "all" -> a11y.auditAllScreens()
                else -> throw ToolError("Use scope screen, full or all.")
            } ?: throw ToolError("Nothing could be audited.")
            val comparison = a11y.baseline.value?.let { dev.dockside.a11y.Baseline.compare(it, result) }
            val app = AppRunner.getInstance(ctx).app?.name ?: ctx.name
            val device = DeviceManager.getInstance(ctx).selected.value?.name ?: "Device"
            when (args.string("format").lowercase()) {
                "junit", "xml" -> dev.dockside.a11y.Exports.junit(result, comparison, app)
                else -> dev.dockside.a11y.Exports.json(result, comparison, app, device)
            }
        },

        tool("rn_release_checks", "Checks the app before a store release and returns the findings, worst first. kind: store (privacy manifest, permission texts, icons, launch screens, versions, unused permissions, target SDK, signing) or security (secrets in the app and its production bundle, tokens in Async Storage / MMKV, plain-HTTP configuration and traffic; the running app is checked too). Each line: severity, area, platform, title, detail, file:line.",
            str("kind", "store or security", "store")) { ctx, args ->
            val service = dev.dockside.release.ReleaseService.getInstance(ctx)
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
            str("value", "To write a value: the text (code for catalogs whose value is a function)", "")) { ctx, args ->
            val catalog = args.string("catalog"); val key = args.string("key")
            val language = args.string("language"); val value = args.string("value")
            val service = dev.dockside.l10n.TranslationService.getInstance(ctx)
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
            str("path", "Path of the build; empty for the most recent one", "")) { ctx, args ->
            val path = args.string("path")
            val service = dev.dockside.release.ReleaseService.getInstance(ctx)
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
    ) + DebugTools.all + WaitTools.all + FlowTools.all + StatusTool.tool).map(::recording).map(::showingScreen).map(::leased).map(::hidingSecrets).map(::logged).map(::hinted) }
}
