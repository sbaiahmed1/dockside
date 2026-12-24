package dev.dockside.ide.mcp

import dev.dockside.core.mcp.ToolError
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpToolHintValue
import com.intellij.mcpserver.annotations.McpToolHints
import com.intellij.mcpserver.mcpCallInfoOrNull
import com.intellij.mcpserver.project
import dev.dockside.core.mcp.McpSession
import dev.dockside.host.dockside
import dev.dockside.mcp.DocksideTools
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * [DocksideTools] in the IDE's own MCP server. That server builds a tool from each annotated
 * function, so each one is repeated here, by name, with the same descriptions and parameters
 * (DocksideMcpToolsetTest checks that they match); the work is done by [DocksideTools].
 */
class DocksideMcpToolset : McpToolset {
    override fun isExperimental(): Boolean = false

    /** Which agent is calling, so that each is told what changed since what it was sent itself. */
    private suspend fun session(): McpSession? = currentCoroutineContext().mcpCallInfoOrNull?.let { info ->
        info.sessionId?.takeIf { it.isNotBlank() }?.let { McpSession(it, info.clientInfo.name) }
    }

    private suspend fun run(name: String, vararg args: Pair<String, Any>): String {
        val project = currentCoroutineContext().project
        val json = buildJsonObject {
            for ((key, value) in args) put(key, when (value) {
                is Number -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> JsonPrimitive(value.toString())
            })
        }
        return try {
            withContext(session() ?: EmptyCoroutineContext) { DocksideTools.call(project.dockside, name, json).text }
        } catch (e: ToolError) {
            throw McpExpectedError(e.message ?: name)
        }
    }

    @McpTool(name = "rn_list_devices")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Lists iOS simulators, Android emulators and connected physical iPhones, iPads and Android phones, marking running (or connected) ones and the selected one.")
    suspend fun listDevices(): String = run("rn_list_devices")

    @McpTool(name = "rn_select_device")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Selects a device (booting it if needed) and shows it in the Dockside view.")
    suspend fun selectDevice(@McpDescription("Device id from rn_list_devices (simulator UDID or AVD name)") id: String): String =
        run("rn_select_device", "id" to id)

    @McpTool(name = "rn_status")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("What the other tools need and whether it is there: the app in the project, the selected device, the running app, Xcode and the Android SDK.")
    suspend fun status(): String = run("rn_status")

    @McpTool(name = "rn_screen")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Lists what is on the device's screen, one element a line: its role, label, test ID (#id), value and state, the point to tap (\"at x,y\", fractions of the screen) and its size. Covers any app, native views and system alerts. The tools that drive the device answer with this themselves.")
    suspend fun screen(): String = run("rn_screen")

    @McpTool(name = "rn_screenshot")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Saves a PNG screenshot of the device screen and returns its path (open the file to see it).")
    suspend fun screenshot(): String = run("rn_screenshot")

    @McpTool(name = "rn_screen_compare")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Compares the device's screen with a picture of it saved earlier under a name, and says which texts changed, moved, appeared or went, and which parts look different, with a picture that outlines them. Save one before you change something, to see that nothing else moved. The status bar's clock and battery, and what moves by itself, are left out. Pictures are kept in the project (.dockside/screens), one set per device.")
    suspend fun screenCompare(@McpDescription("What the picture is called, such as the screen's name") name: String, @McpDescription("Save the screen under this name instead, replacing the one before") save: Boolean = false): String =
        run("rn_screen_compare", "name" to name, "save" to save)

    @McpTool(name = "rn_tap")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Taps the device screen at a point given as fractions of its width and height. With hold_ms, keeps the finger down that long, such as 600 for a long press. With screenshot, takes a picture just before the finger goes up, to see how a control looks while it is pressed. Answers with what is on the screen once it settles.")
    suspend fun tap(@McpDescription("0 = left edge, 1 = right edge") x: Double, @McpDescription("0 = top edge, 1 = bottom edge") y: Double,
        @McpDescription("How long the finger stays down, 0 to 3000. React Native takes 500 or more for a long press") hold_ms: Int = 0, @McpDescription("Also take a picture while the finger is down (after 300 ms without hold_ms). Not on a device driven through adb, such as a phone") screenshot: Boolean = false,
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String =
        run("rn_tap", "x" to x, "y" to y, "hold_ms" to hold_ms, "screenshot" to screenshot, "screen" to screen)

    @McpTool(name = "rn_clear_app_data")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Empties what the app stored on a simulator or an Android device (not on an iPhone or iPad) and starts it again, as if just installed: files, preferences, databases and caches, and on Android its permissions too. Quicker than installing it again. On a simulator what it shares with other apps (app groups) stays, and so does the keychain unless keychain is true: a sign-in kept there survives. Answers with what is on the screen once it settles.")
    suspend fun clearAppData(
        @McpDescription("On a simulator, also empty the keychain, where sign-in tokens outlive the app. It is that of all its apps: they are signed out too") keychain: Boolean = false,
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_clear_app_data", "keychain" to keychain, "screen" to screen)

    @McpTool(name = "rn_alert")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Answers the alert that is open: a permission question or another alert of the system, or the app's own. Press a button by its label, or accept or dismiss one whose buttons the device tells apart (Android's, most permission questions, one with a single button). Waits for the alert to appear. With neither, reads the alert that is open now. Answers with what is on the screen once it settles.")
    suspend fun alert(
        @McpDescription("The label of the button to press, or a part that only one has") button: String = "",
        @McpDescription("accept or dismiss, instead of a label") action: String = "",
        @McpDescription("With button or action: how long to wait for the alert, 0 to 120000") timeout_ms: Int = 3_000,
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_alert", "button" to button, "action" to action, "timeout_ms" to timeout_ms, "screen" to screen)

    @McpTool(name = "rn_swipe")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Swipes between two points (fractions of the screen). Swipe up (fromY > toY) to scroll content down. Answers with what is on the screen once it settles.")
    suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, @McpDescription("Duration in milliseconds") durationMs: Int = 300, @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String =
        run("rn_swipe", "fromX" to fromX, "fromY" to fromY, "toX" to toX, "toY" to toY, "durationMs" to durationMs, "screen" to screen)

    @McpTool(name = "rn_type_text")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Types text into the focused field. Use rn_press_key for Enter, Backspace, arrows. For a password or another secret write {{secret:NAME}}: Dockside types its value and shows you only the name (one shorter than 4 characters may still show, and one shorter than 6 inside a longer word or number); an unknown name answers with those there are. Answers with what is on the screen once it settles.")
    suspend fun typeText(@McpDescription("The text; may be empty with clear, to only empty the field") text: String, @McpDescription("Empty the field first, instead of typing where its cursor is") clear: Boolean = false, @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String = run("rn_type_text", "text" to text, "clear" to clear, "screen" to screen)

    @McpTool(name = "rn_press_key")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Presses a special key: Enter, Escape, Backspace, Tab, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight. Answers with what is on the screen once it settles.")
    suspend fun pressKey(key: String, @McpDescription("How often, 1 to 100") times: Int = 1, @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String = run("rn_press_key", "key" to key, "times" to times, "screen" to screen)

    @McpTool(name = "rn_press_button")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Presses a hardware button: home, back (Android), app_switch (Android), lock, volume_up, volume_down. Answers with what is on the screen once it settles.")
    suspend fun pressButton(button: String, @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String = run("rn_press_button", "button" to button, "screen" to screen)

    @McpTool(name = "rn_fold")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Folds or unfolds a foldable iPhone simulator (iPhone Duo): it then shows its outer or its inner screen, of another size. rn_screen and taps are about the one shown. A hinge stopped half way may keep the screen it had.")
    suspend fun fold(@McpDescription("closed, half_open, open, or the angle of the hinge from 0 (closed) to 180 (open)") to: String): String =
        run("rn_fold", "to" to to)

    @McpTool(name = "rn_rotate")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Rotates the device: to portrait, landscape_left, landscape_right or portrait_upside_down, or a quarter turn clockwise from where it is when orientation is empty. Returns the orientation it is in now. Answers with what is on the screen once it settles.")
    suspend fun rotate(@McpDescription("portrait, landscape_left, landscape_right or portrait_upside_down; empty for a quarter turn") orientation: String = "", @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String =
        run("rn_rotate", "orientation" to orientation, "screen" to screen)

    @McpTool(name = "rn_sequence")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("Runs several tools in one call, in order, for steps known in advance (tap, type, press Enter, swipe to scroll). Stops at the first step that fails and says which; the steps after it do not run. Returns each step's result and what is on the screen at the end.")
    suspend fun sequence(
        @McpDescription("JSON array of steps, each {\"tool\": \"rn_tap\", \"args\": {\"x\": 0.5, \"y\": 0.4}, \"wait_ms\": 500}; args is optional; wait_ms is a fixed pause after the step, 0 to 10000. Without it the next step runs once the screen settles, within about a second; two taps at the same point make a double tap") steps: String,
        @McpDescription("Also take a screenshot after the last step") screenshot: Boolean = false,
        @McpDescription("Answer with the screen at the end (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_sequence", "steps" to steps, "screenshot" to screenshot, "screen" to screen)

    @McpTool(name = "rn_await_element")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Waits until an element on the device's screen is visible, hidden, exists, or holds a text. Give text, id or role; all that are given must match. Fails when the time is up, and says what was there instead. Answers with what is on the screen once it settles.")
    suspend fun awaitElement(
        @McpDescription("Part of its label or value, in any case") text: String = "",
        @McpDescription("Its test ID") id: String = "",
        @McpDescription("Part of its role as rn_screen shows it, such as button") role: String = "",
        @McpDescription("visible, hidden (also when it was never there), exists (also outside the screen) or text (its first match holds expected)") condition: String = "visible",
        @McpDescription("With condition text: what its label or value must hold") expected: String = "",
        @McpDescription("How long to wait, 0 to 120000") timeout_ms: Int = 5_000,
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_await_element", "text" to text, "id" to id, "role" to role, "condition" to condition, "expected" to expected, "timeout_ms" to timeout_ms, "screen" to screen)

    @McpTool(name = "rn_await_idle")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Waits until the device's screen stands still: nothing on it moved or changed, texts included, for 600 ms. For the end of an animation or a transition. A spinner whose label stays the same does not count as moving. Answers with what is on the screen once it settles.")
    suspend fun awaitIdle(
        @McpDescription("How long to wait, 0 to 120000") timeout_ms: Int = 5_000,
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_await_idle", "timeout_ms" to timeout_ms, "screen" to screen)

    @McpTool(name = "rn_await_request")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Waits until the app has sent a request and it was answered, and returns it. Give url, method, status or body; all that are given must match. With absent, checks that no such request is sent in that time. Counts requests sent shortly before the call too, so it can follow the tap that sends one.")
    suspend fun awaitRequest(
        @McpDescription("Part of the URL, or of a GraphQL operation's name") url: String = "",
        @McpDescription("HTTP method") method: String = "",
        @McpDescription("Status such as 201, or 4xx for any of them") status: String = "",
        @McpDescription("Text in the request's or the response's body") body: String = "",
        @McpDescription("Check that none is sent (url, method and body of the request only)") absent: Boolean = false,
        @McpDescription("Count requests sent up to this long before the call") since_ms: Int = 3_000,
        @McpDescription("How long to wait, 0 to 120000") timeout_ms: Int = 10_000,
    ): String = run("rn_await_request", "url" to url, "method" to method, "status" to status, "body" to body, "absent" to absent, "since_ms" to since_ms, "timeout_ms" to timeout_ms)

    @McpTool(name = "rn_flow_record")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("Records a UI test as a Maestro flow in the project's .maestro folder, which also runs in CI. start begins; step plays Maestro steps on the device and keeps those that pass; undo drops the last one; save writes the flow; cancel drops it. Begin with launchApp, so that it does not depend on where the app is, and check what the test is for with assertVisible. Ask the user first when a step writes to a real server, such as a payment: it does so now and each time the flow plays. Answers with what is on the screen once it settles.")
    suspend fun flowRecord(
        @McpDescription("start, step, undo, save or cancel") action: String,
        @McpDescription("With step: Maestro YAML, one or more, such as \"- tapOn: \\\"Save\\\"\" or \"- tapOn:\\n    id: \\\"save\\\"\". text and id are whole, or regular expressions; a point is \"50%,25%\". Commands: launchApp, tapOn, longPressOn, inputText, eraseText, pressKey, swipe, back, assertVisible, assertNotVisible, extendedWaitUntil, waitForAnimationToEnd, openLink. For a secret, inputText: \"\${NAME}\". Also assertRequest: {url: \"/login\", method: POST, status: 2xx, body: \"text\"} and assertNoRequest, for what the app sent since the last step that did something (assertNoRequest not right after launchApp, whose requests are not seen); Maestro skips these two") steps: String = "",
        @McpDescription("With save: the flow's name") name: String = "",
        @McpDescription("With save: replace a flow that has this name") overwrite: Boolean = false,
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_flow_record", "action" to action, "steps" to steps, "name" to name, "overwrite" to overwrite, "screen" to screen)

    @McpTool(name = "rn_flow_run")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("Plays a Maestro flow of the project (.maestro) on the device and says which step failed and why. Without name, lists the flows. Ask the user first when it writes to a real server, such as a payment. Answers with what is on the screen once it settles.")
    suspend fun flowRun(
        @McpDescription("The flow's file name; empty to list them") name: String = "",
        @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true,
    ): String = run("rn_flow_run", "name" to name, "screen" to screen)

    @McpTool(name = "rn_run_app")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Builds (only when native code changed), installs and launches the app on the selected device, and waits for it. For an app with flavours (see rn_flavors), runs the chosen one, or the one given.")
    suspend fun runApp(
        @McpDescription("Force a native rebuild") rebuild: Boolean = false,
        @McpDescription("Flavour to run (a name from rn_flavors, e.g. int); empty for the one chosen in the IDE") flavor: String = "",
        @McpDescription("JSON object of what to start the app with, such as {\"skipOnboarding\": true, \"user\": \"ada\"}; kept when it is restarted, until the next run. iOS gets them as -name value, Android as extras of its intent: the app has to read them. A text may hold {{secret:NAME}}, whose value answers hide unless it is shorter than 4 characters (6 inside a longer word or number)") arguments: String = "",
    ): String = run("rn_run_app", "rebuild" to rebuild, "flavor" to flavor, "arguments" to arguments)

    @McpTool(name = "rn_flavors")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's flavours (environments such as int / qua / prd, declared in app.config.ts through process.env, package.json scripts, .env.<name> files or eas.json profiles): each with its variables, the default and the one Run App uses. Give select to choose the flavour for the next runs.")
    suspend fun flavors(@McpDescription("Flavour to choose for the next runs; empty to only list them") select: String = ""): String =
        run("rn_flavors", "select" to select)

    @McpTool(name = "rn_reload")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Reloads the app's JavaScript.")
    suspend fun reload(): String = run("rn_reload")

    @McpTool(name = "rn_logs")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Returns recent JavaScript console output and uncaught errors, with source locations.")
    suspend fun logs(
        @McpDescription("Minimum level: debug, log, info, warn, error") level: String = "log",
        @McpDescription("Maximum number of entries, newest last") limit: Int = 100,
    ): String = run("rn_logs", "level" to level, "limit" to limit)

    @McpTool(name = "rn_network_requests")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Lists recent network requests made by the app, with the line of the project's code that made each one when known. GraphQL requests also give their operations, and the errors their response carried.")
    suspend fun networkRequests(@McpDescription("Maximum number, newest last") limit: Int = 50): String =
        run("rn_network_requests", "limit" to limit)

    @McpTool(name = "rn_network_request_details")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Headers and bodies of one request from rn_network_requests, the JavaScript call stack that made it (file:line) when known, and the request as a cURL command. Send it again, changed or not, with rn_network_resend.")
    suspend fun networkRequestDetails(id: String): String = run("rn_network_request_details", "id" to id)

    @McpTool(name = "rn_inspect_at")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Finds the React components at a point of the screen (fractions) and where they are defined in the source. Over native UI (an alert, a native menu or sheet), names the native element and what opened it.")
    suspend fun inspectAt(x: Double, y: Double): String = run("rn_inspect_at", "x" to x, "y" to y)

    @McpTool(name = "rn_inspect_mode")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Switches Inspect Element on the device panel on or off. While on, the user's pointer inspects components instead of touching the device, and rn_inspect_at outlines what it found.")
    suspend fun inspectMode(@McpDescription("true to switch it on, false to switch it off") on: Boolean): String = run("rn_inspect_mode", "on" to on)

    @McpTool(name = "rn_current_route")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's current navigation route and the known routes.")
    suspend fun currentRoute(): String = run("rn_current_route")

    @McpTool(name = "rn_navigate")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Navigates the app: a path like /settings (Expo Router), route names separated by /, or a full deep link URL. Answers with what is on the screen once it settles.")
    suspend fun navigate(target: String, @McpDescription("Answer with the screen afterwards (see rn_screen)") screen: Boolean = true): String = run("rn_navigate", "target" to target, "screen" to screen)

    @McpTool(name = "rn_set_appearance")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Switches the device between light and dark mode.")
    suspend fun setAppearance(@McpDescription("light or dark") appearance: String): String =
        run("rn_set_appearance", "appearance" to appearance)

    @McpTool(name = "rn_evaluate_js")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("Evaluates a JavaScript expression in the running app (development builds) and returns its JSON value.")
    suspend fun evaluate(expression: String): String = run("rn_evaluate_js", "expression" to expression)

    @McpTool(name = "rn_accessibility_audit")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Audits the app's accessibility (EN 301 549 / WCAG) and returns the result as JSON (or JUnit XML for CI). scope: screen (the screen shown), full (also text size, dark mode, landscape, motion, Reduce Motion; takes about a minute) or all (every route). With a saved baseline, issues are marked new or open and fixed ones are listed.")
    suspend fun accessibilityAudit(
        @McpDescription("screen, full or all") scope: String = "screen",
        @McpDescription("json or junit") format: String = "json",
    ): String = run("rn_accessibility_audit", "scope" to scope, "format" to format)

    @McpTool(name = "rn_release_checks")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Checks the app before a store release and returns the findings, worst first. kind: store (privacy manifest, permission texts, icons, launch screens, versions, unused permissions, target SDK, signing) or security (secrets in the app and its production bundle, tokens in Async Storage / MMKV, plain-HTTP configuration and traffic; the running app is checked too). Each line: severity, area, platform, title, detail, file:line.")
    suspend fun releaseChecks(@McpDescription("store or security") kind: String = "store"): String = run("rn_release_checks", "kind" to kind)

    @McpTool(name = "rn_translations")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's translation files (JSON catalogs such as i18next, catalogs written in TypeScript/JavaScript as one object per language, iOS .strings, Android strings.xml) and what needs fixing: keys missing in a language, empty values, values left as in the source language, placeholders that differ from the source, and keys no code uses. One line per problem: catalog, key, language, problem, value, source value, file:line. With catalog and key and language and value, writes that translation instead (added when missing; the file keeps its formatting).")
    suspend fun translations(
        @McpDescription("Only this catalog (its name as listed, or part of it); empty for all") catalog: String = "",
        @McpDescription("To write a value: the key") key: String = "",
        @McpDescription("To write a value: the language code, as listed") language: String = "",
        @McpDescription("To write a value: the text (code for catalogs whose value is a function)") value: String = "",
    ): String = run("rn_translations", "catalog" to catalog, "key" to key, "language" to language, "value" to value)

    @McpTool(name = "rn_app_size")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Breaks down the size of a built app (APK, AAB, IPA, .app or .xcarchive) by category: code, native libraries, frameworks, JavaScript bundle, assets, resources. Without a path, the project's most recent build. Sizes in bytes, compressed and uncompressed, with the change since the platform's previous report.")
    suspend fun appSize(@McpDescription("Path of the build; empty for the most recent one") path: String = ""): String = run("rn_app_size", "path" to path)

    @McpTool(name = "rn_previews")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Lists the component previews registered in the running app with preview() from dockside-preview: number, title and file:line. Show one with rn_preview_show.")
    suspend fun previews(): String = run("rn_previews")

    @McpTool(name = "rn_preview_show")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Shows one preview alone on the device and returns its props (each with its type and value). props sets some of them (a JSON object; null removes one); width gives the frame a width in points (0: the screen's).")
    suspend fun previewShow(
        @McpDescription("Preview number or title from rn_previews") id: String,
        @McpDescription("JSON object of props to set, e.g. {\"disabled\": true}") props: String = "",
        @McpDescription("Frame width in points; 0 for the screen width") width: Int = 0,
    ): String = run("rn_preview_show", "id" to id, "props" to props, "width" to width)

    @McpTool(name = "rn_preview_close")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Leaves the preview and goes back to the app.")
    suspend fun previewClose(): String = run("rn_preview_close")

    @McpTool(name = "rn_component_tree")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's React component tree: one component per line, indented, with its id (#n) for rn_component_details. host includes native views (View, Text). find lists only the components whose name contains it, each with its owners.")
    suspend fun componentTree(
        @McpDescription("Include host components") host: Boolean = false,
        @McpDescription("Maximum depth") depth: Int = 40,
        @McpDescription("Maximum number of lines") limit: Int = 400,
        @McpDescription("Only components whose name contains this text") find: String = "",
    ): String = run("rn_component_tree", "host" to host, "depth" to depth, "limit" to limit, "find" to find)

    @McpTool(name = "rn_component_details")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("A component's props, hooks (with their state) and class state, its owners, and where it is defined and used. Editable values show their path for rn_component_edit.")
    suspend fun componentDetails(
        @McpDescription("Component id from rn_component_tree") id: Int,
    ): String = run("rn_component_details", "id" to id)

    @McpTool(name = "rn_component_edit")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Changes a value of a mounted component live: a prop, a hook's state (useState / useReducer) or a class component's state.")
    suspend fun componentEdit(
        @McpDescription("Component id") id: Int,
        @McpDescription("prop, hook:<index> or state") target: String,
        @McpDescription("JSON array path of the value, as rn_component_details shows it") path: String,
        @McpDescription("The new value as JSON") value: String,
    ): String = run("rn_component_edit", "id" to id, "target" to target, "path" to path, "value" to value)

    @McpTool(name = "rn_state")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's Redux, Zustand, Jotai and React Query stores: current state (JSON) and the latest actions with what each changed. store narrows to one.")
    suspend fun state(
        @McpDescription("Store name or id; empty for all") store: String = "",
        @McpDescription("Latest actions to list per store") history: Int = 20,
        @McpDescription("Maximum characters of state per store") maxChars: Int = 20000,
    ): String = run("rn_state", "store" to store, "history" to history, "maxChars" to maxChars)

    @McpTool(name = "rn_state_jump")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Time travel: puts a store back to its state after one action (its #seq from rn_state).")
    suspend fun stateJump(
        @McpDescription("Store name or id") store: String,
        @McpDescription("Action number from rn_state") seq: Int,
    ): String = run("rn_state_jump", "store" to store, "seq" to seq)

    @McpTool(name = "rn_storage")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's storage: Async Storage, MMKV and SecureStore entries, and its SQLite databases. With store and key, writes value instead (delete: true removes the key).")
    suspend fun storage(
        @McpDescription("To write: asyncStorage, secureStore or mmkv:<id>") store: String = "",
        @McpDescription("To write: the key") key: String = "",
        @McpDescription("To write: the value") value: String = "",
        @McpDescription("Remove the key") delete: Boolean = false,
    ): String = run("rn_storage", "store" to store, "key" to key, "value" to value, "delete" to delete)

    @McpTool(name = "rn_sqlite")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Runs SQL on one of the app's SQLite databases (from rn_storage) and returns the rows, tab separated.")
    suspend fun sqlite(
        database: String,
        sql: String,
        @McpDescription("Maximum rows") limit: Int = 200,
    ): String = run("rn_sqlite", "database" to database, "sql" to sql, "limit" to limit)

    @McpTool(name = "rn_crashes")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The app's native crashes on the selected device (iOS crash reports, Android Java and native crashes), newest first, with the crashing thread; frames in the project show file:line.")
    suspend fun crashes(
        @McpDescription("Maximum number of crashes") limit: Int = 5,
        @McpDescription("Include the full report of the newest one") raw: Boolean = false,
    ): String = run("rn_crashes", "limit" to limit, "raw" to raw)

    @McpTool(name = "rn_native_logs")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Recent native log lines of the app launched by Dockside (iOS unified log, Android logcat), newest last. filter keeps lines containing it (case-insensitive). The last line gives a cursor: pass it as after to get only the lines logged since.")
    suspend fun nativeLogs(
        @McpDescription("Text the lines must contain") filter: String = "",
        @McpDescription("Maximum number of lines") limit: Int = 200,
        @McpDescription("Cursor from an earlier call: only lines logged after it; 0 for the latest lines") after: Long = 0,
    ): String = run("rn_native_logs", "filter" to filter, "limit" to limit, "after" to after)

    @McpTool(name = "rn_network_conditions")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, idempotentHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Throttles the app's network or takes it offline (requests from fetch / XMLHttpRequest), and drops a share of requests. Without arguments, tells the current setting.")
    suspend fun networkConditions(
        @McpDescription("none, fast_4g, g4, g3, slow_3g, edge or offline; empty to keep") profile: String = "",
        @McpDescription("Share of requests to drop, 0..100; -1 to keep") loss: Int = -1,
    ): String = run("rn_network_conditions", "profile" to profile, "loss" to loss)

    @McpTool(name = "rn_network_mocks")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Mocks, delays, fails or pauses the app's requests whose URL contains a text. rules is a JSON array replacing all rules: [{\"url\": \"/api/user\", \"method\": \"GET\", \"action\": \"mock\" | \"fail\" | \"pause\", \"status\": 200, \"body\": \"{...}\", \"contentType\": \"application/json\", \"delayMs\": 0}]; [] removes them. Without rules, lists the rules, the paused requests and what was handled. Paused requests wait for rn_network_release.")
    suspend fun networkMocks(
        @McpDescription("JSON array of rules; empty to only list") rules: String = "",
    ): String = run("rn_network_mocks", "rules" to rules)

    @McpTool(name = "rn_network_release")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Lets a request paused by a pause rule go on (proceed: true) or fail.")
    suspend fun networkRelease(
        @McpDescription("Paused request id from rn_network_mocks") id: Int,
        @McpDescription("true: send it on; false: fail it") proceed: Boolean = true,
    ): String = run("rn_network_release", "id" to id, "proceed" to proceed)

    @McpTool(name = "rn_phone")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Has the Android emulator receive a text message (such as a sign-in code) or a phone call, as from the phone network: to test code autofill, or an app that is interrupted. A call rings in a banner that rn_screen does not list, until answer or hang_up.")
    suspend fun phone(
        @McpDescription("text, call, answer (the call that rings) or hang_up") action: String,
        @McpDescription("The number it comes from: digits, with + before them if you like") number: String = "5551234",
        @McpDescription("With action text: the message. The emulator loses most emoji") text: String = "",
    ): String = run("rn_phone", "action" to action, "number" to number, "text" to text)

    @McpTool(name = "rn_app_files")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The files the app keeps on the device (documents, caches, temporary files) on a simulator or, for a debug build, on Android. With the path of a folder lists it; with that of a file returns its text, or copies it to this computer and returns where when it is not text or longer than max_chars. A secret in the text shows as its name (one shorter than 4 characters may still show, and one shorter than 6 inside a longer word or number).")
    suspend fun appFiles(
        @McpDescription("Relative to the app's data folder, such as Documents or files/log.txt; empty for the top") path: String = "",
        @McpDescription("The longest text to return, up to 100000") max_chars: Int = 20_000,
    ): String = run("rn_app_files", "path" to path, "max_chars" to max_chars)

    @McpTool(name = "rn_send_file")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Adds a file of this computer to a simulator or an Android device, where the app's pickers find it: a photo or video in its photos, contacts (.vcf) on a simulator in Contacts, anything else in Files (Downloads on Android).")
    suspend fun sendFile(
        @McpDescription("Absolute path, or relative to the project") path: String,
    ): String = run("rn_send_file", "path" to path)

    @McpTool(name = "rn_send_push")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Sends a push notification to the app on the simulator or emulator. data is the JSON payload's custom data.")
    suspend fun sendPush(
        title: String,
        body: String = "",
        @McpDescription("JSON object") data: String = "{}",
        @McpDescription("Allow notifications first when the app may not show them (restarts an iOS simulator)") allow: Boolean = false,
    ): String = run("rn_send_push", "title" to title, "body" to body, "data" to data, "allow" to allow)

    @McpTool(name = "rn_record")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Screen video of the device as MP4: start, stop (returns the file), or replay (saves the last 30 seconds, which are always kept). Shows where the screen is touched.")
    suspend fun record(
        @McpDescription("start, stop or replay") action: String,
        @McpDescription("With start: cut the parts where nothing moves to a second each") shorten: Boolean = false,
    ): String = run("rn_record", "action" to action, "shorten" to shorten)

    @McpTool(name = "rn_device_settings")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Changes a device setting. setting and value: text_size (xs, s, m, l, xl, xxl, a11y), contrast (on/off), reduce_motion (on/off), locale (e.g. fr-FR; reset for the default), location (\"lat,lng\"), clean_status_bar (on/off), permission (<name>:grant|revoke|reset, names camera, microphone, photos, location, contacts, calendar, notifications, motion, reminders), biometric (match / fail: scan a finger or face), biometric_enrolled (on/off), clipboard (text to put on the device's clipboard, which may hold {{secret:NAME}} as in rn_type_text), open_url (a URL).")
    suspend fun deviceSettings(
        setting: String,
        value: String,
    ): String = run("rn_device_settings", "setting" to setting, "value" to value)

    @McpTool(name = "rn_device_clipboard")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Reads the text on the device's clipboard, such as a code, an ID or a link the app copied (a simulator or an Android emulator). To put text on it, use rn_device_settings with setting clipboard.")
    suspend fun deviceClipboard(): String = run("rn_device_clipboard")

    @McpTool(name = "rn_performance")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Performance of the running app. monitor: samples for the given seconds and returns JS frame rate, JS thread load, heap, longest frame, UI frame rate and jank (Android), CPU and memory, plus commits slower than a frame. renders: records React renders for the given seconds (interact meanwhile) and returns the slowest components with why they rendered. startup: the measured launch times. For where JavaScript time goes, use rn_cpu_profile.")
    suspend fun performance(
        @McpDescription("monitor, renders or startup") mode: String = "monitor",
        @McpDescription("How long to measure") seconds: Int = 5,
    ): String = run("rn_performance", "mode" to mode, "seconds" to seconds)

    @McpTool(name = "rn_cpu_profile")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Profiles where the app's JavaScript thread spends its time (Hermes sampling profiler) for the given seconds; interact with the app meanwhile (or start with action start, interact, then call with action stop). Returns the busiest functions by self and total time with file:line, time by package, and the hottest call paths; the profile is also saved as a .cpuprofile file and shown as a flame graph in the Performance tab.")
    suspend fun cpuProfile(
        @McpDescription("How long to profile (with action profile)") seconds: Int = 5,
        @McpDescription("profile (for the given seconds), start or stop") action: String = "profile",
        @McpDescription("Functions to list per section") limit: Int = 25,
    ): String = run("rn_cpu_profile", "seconds" to seconds, "action" to action, "limit" to limit)

    @McpTool(name = "rn_memory")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Finds what grows in the JS heap: baseline takes a heap snapshot; do the action that may leak (e.g. open and close a screen) and call compare, which lists the object groups that grew, with retaining paths.")
    suspend fun memory(
        @McpDescription("baseline or compare") action: String,
    ): String = run("rn_memory", "action" to action)

    @McpTool(name = "rn_timeline")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("What happened in the app recently, on one time axis, oldest first: touches, keys and buttons (from the user or an agent), route changes, launches and reloads, console logs, network requests, state actions, slow frames, errors and crashes. Times are seconds before now. details adds each event's details; report also saves a bug report (one HTML file with the last 30 seconds of video and these events) and returns its path.")
    suspend fun timeline(
        @McpDescription("How far back to look") seconds: Int = 30,
        @McpDescription("Only these kinds, comma separated (input, route, app, logs, network, state, slow frames, errors); empty for all") lanes: String = "",
        @McpDescription("Include each event's details") details: Boolean = false,
        @McpDescription("Also save a bug report HTML file") report: Boolean = false,
    ): String = run("rn_timeline", "seconds" to seconds, "lanes" to lanes, "details" to details, "report" to report)

    @McpTool(name = "rn_network_resend")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.FALSE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("Sends a captured request again from the app (its own networking: same cookies, certificates and mocks), optionally changed, and lists it in rn_network_requests like any other. Values left empty keep the original's.")
    suspend fun networkResend(
        @McpDescription("Request id from rn_network_requests") id: String,
        @McpDescription("Another method, e.g. POST") method: String = "",
        @McpDescription("Another URL") url: String = "",
        @McpDescription("JSON object of headers to set or replace; a null value removes one") headers: String = "",
        @McpDescription("Another body") body: String = "",
    ): String = run("rn_network_resend", "id" to id, "method" to method, "url" to url, "headers" to headers, "body" to body)

    @McpTool(name = "rn_app_tools")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("The commands and panels the app registered for debugging with command() and panel() from dockside-preview: each command with its description and arguments (run one with rn_app_command), each panel with its description (read one with rn_app_panel).")
    suspend fun appTools(): String = run("rn_app_tools")

    @McpTool(name = "rn_app_command")
    @McpToolHints(readOnlyHint = McpToolHintValue.FALSE, destructiveHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.TRUE)
    @McpDescription("Runs a command the app registered (see rn_app_tools), e.g. log in as a test user or clear the cart, and returns what it returned as JSON.")
    suspend fun appCommand(
        @McpDescription("The command's name, as rn_app_tools lists it") name: String,
        @McpDescription("JSON object of its arguments, e.g. {\"email\": \"a@b.c\"}") args: String = "{}",
    ): String = run("rn_app_command", "name" to name, "args" to args)

    @McpTool(name = "rn_app_panel")
    @McpToolHints(readOnlyHint = McpToolHintValue.TRUE, openWorldHint = McpToolHintValue.FALSE)
    @McpDescription("Reads a panel the app registered (see rn_app_tools): its data now, as JSON.")
    suspend fun appPanel(@McpDescription("The panel's name, as rn_app_tools lists it") name: String): String = run("rn_app_panel", "name" to name)
}
