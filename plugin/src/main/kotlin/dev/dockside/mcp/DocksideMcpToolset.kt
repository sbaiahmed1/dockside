package dev.dockside.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * [DocksideTools] in the IDE's own MCP server. That server builds a tool from each annotated
 * function, so each one is repeated here, by name, with the same descriptions and parameters
 * (DocksideMcpToolsetTest checks that they match); the work is done by [DocksideTools].
 */
class DocksideMcpToolset : McpToolset {
    override fun isExperimental(): Boolean = false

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
            DocksideTools.call(project, name, json).text
        } catch (e: ToolError) {
            throw McpExpectedError(e.message ?: name)
        }
    }

    @McpTool(name = "rn_list_devices")
    @McpDescription("Lists iOS simulators, Android emulators and connected physical iPhones, iPads and Android phones, marking running (or connected) ones and the selected one.")
    suspend fun listDevices(): String = run("rn_list_devices")

    @McpTool(name = "rn_select_device")
    @McpDescription("Selects a device (booting it if needed) and shows it in the Dockside tool window.")
    suspend fun selectDevice(@McpDescription("Device id from rn_list_devices (simulator UDID or AVD name)") id: String): String =
        run("rn_select_device", "id" to id)

    @McpTool(name = "rn_screenshot")
    @McpDescription("Saves a PNG screenshot of the device screen and returns its path (open the file to see it).")
    suspend fun screenshot(): String = run("rn_screenshot")

    @McpTool(name = "rn_tap")
    @McpDescription("Taps the device screen at a point given as fractions of its width and height.")
    suspend fun tap(@McpDescription("0 = left edge, 1 = right edge") x: Double, @McpDescription("0 = top edge, 1 = bottom edge") y: Double): String =
        run("rn_tap", "x" to x, "y" to y)

    @McpTool(name = "rn_swipe")
    @McpDescription("Swipes between two points (fractions of the screen). Swipe up (fromY > toY) to scroll content down.")
    suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, @McpDescription("Duration in milliseconds") durationMs: Int = 300): String =
        run("rn_swipe", "fromX" to fromX, "fromY" to fromY, "toX" to toX, "toY" to toY, "durationMs" to durationMs)

    @McpTool(name = "rn_type_text")
    @McpDescription("Types text into the focused field. Use rn_press_key for Enter, Backspace, arrows.")
    suspend fun typeText(text: String): String = run("rn_type_text", "text" to text)

    @McpTool(name = "rn_press_key")
    @McpDescription("Presses a special key: Enter, Escape, Backspace, Tab, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight.")
    suspend fun pressKey(key: String): String = run("rn_press_key", "key" to key)

    @McpTool(name = "rn_press_button")
    @McpDescription("Presses a hardware button: home, back (Android), app_switch (Android), lock, volume_up, volume_down.")
    suspend fun pressButton(button: String): String = run("rn_press_button", "button" to button)

    @McpTool(name = "rn_run_app")
    @McpDescription("Builds (only when native code changed), installs and launches the app on the selected device, and waits for it. For an app with flavours (see rn_flavors), runs the chosen one, or the one given.")
    suspend fun runApp(
        @McpDescription("Force a native rebuild") rebuild: Boolean = false,
        @McpDescription("Flavour to run (a name from rn_flavors, e.g. int); empty for the one chosen in the IDE") flavor: String = "",
    ): String = run("rn_run_app", "rebuild" to rebuild, "flavor" to flavor)

    @McpTool(name = "rn_flavors")
    @McpDescription("The app's flavours (environments such as int / qua / prd, declared in app.config.ts through process.env, package.json scripts, .env.<name> files or eas.json profiles): each with its variables, the default and the one Run App uses. Give select to choose the flavour for the next runs.")
    suspend fun flavors(@McpDescription("Flavour to choose for the next runs; empty to only list them") select: String = ""): String =
        run("rn_flavors", "select" to select)

    @McpTool(name = "rn_reload")
    @McpDescription("Reloads the app's JavaScript.")
    suspend fun reload(): String = run("rn_reload")

    @McpTool(name = "rn_logs")
    @McpDescription("Returns recent JavaScript console output and uncaught errors, with source locations.")
    suspend fun logs(
        @McpDescription("Minimum level: debug, log, info, warn, error") level: String = "log",
        @McpDescription("Maximum number of entries, newest last") limit: Int = 100,
    ): String = run("rn_logs", "level" to level, "limit" to limit)

    @McpTool(name = "rn_network_requests")
    @McpDescription("Lists recent network requests made by the app.")
    suspend fun networkRequests(@McpDescription("Maximum number, newest last") limit: Int = 50): String =
        run("rn_network_requests", "limit" to limit)

    @McpTool(name = "rn_network_request_details")
    @McpDescription("Headers and bodies of one request from rn_network_requests.")
    suspend fun networkRequestDetails(id: String): String = run("rn_network_request_details", "id" to id)

    @McpTool(name = "rn_inspect_at")
    @McpDescription("Finds the React components at a point of the screen (fractions) and where they are defined in the source.")
    suspend fun inspectAt(x: Double, y: Double): String = run("rn_inspect_at", "x" to x, "y" to y)

    @McpTool(name = "rn_inspect_mode")
    @McpDescription("Switches Inspect Element on the device panel on or off. While on, the user's pointer inspects components instead of touching the device, and rn_inspect_at outlines what it found.")
    suspend fun inspectMode(@McpDescription("true to switch it on, false to switch it off") on: Boolean): String = run("rn_inspect_mode", "on" to on)

    @McpTool(name = "rn_current_route")
    @McpDescription("The app's current navigation route and the known routes.")
    suspend fun currentRoute(): String = run("rn_current_route")

    @McpTool(name = "rn_navigate")
    @McpDescription("Navigates the app: a path like /settings (Expo Router), route names separated by /, or a full deep link URL.")
    suspend fun navigate(target: String): String = run("rn_navigate", "target" to target)

    @McpTool(name = "rn_set_appearance")
    @McpDescription("Switches the device between light and dark mode.")
    suspend fun setAppearance(@McpDescription("light or dark") appearance: String): String =
        run("rn_set_appearance", "appearance" to appearance)

    @McpTool(name = "rn_evaluate_js")
    @McpDescription("Evaluates a JavaScript expression in the running app (development builds) and returns its JSON value.")
    suspend fun evaluate(expression: String): String = run("rn_evaluate_js", "expression" to expression)

    @McpTool(name = "rn_accessibility_audit")
    @McpDescription("Audits the app's accessibility (EN 301 549 / WCAG) and returns the result as JSON (or JUnit XML for CI). scope: screen (the screen shown), full (also text size, dark mode, landscape, motion, Reduce Motion; takes about a minute) or all (every route). With a saved baseline, issues are marked new or open and fixed ones are listed.")
    suspend fun accessibilityAudit(
        @McpDescription("screen, full or all") scope: String = "screen",
        @McpDescription("json or junit") format: String = "json",
    ): String = run("rn_accessibility_audit", "scope" to scope, "format" to format)

    @McpTool(name = "rn_release_checks")
    @McpDescription("Checks the app before a store release and returns the findings, worst first. kind: store (privacy manifest, permission texts, icons, launch screens, versions, unused permissions, target SDK, signing) or security (secrets in the app and its production bundle, tokens in Async Storage / MMKV, plain-HTTP configuration and traffic; the running app is checked too). Each line: severity, area, platform, title, detail, file:line.")
    suspend fun releaseChecks(@McpDescription("store or security") kind: String = "store"): String = run("rn_release_checks", "kind" to kind)

    @McpTool(name = "rn_translations")
    @McpDescription("The app's translation files (JSON catalogs such as i18next, catalogs written in TypeScript/JavaScript as one object per language, iOS .strings, Android strings.xml) and what needs fixing: keys missing in a language, empty values, values left as in the source language, placeholders that differ from the source, and keys no code uses. One line per problem: catalog, key, language, problem, value, source value, file:line. With catalog and key and language and value, writes that translation instead (added when missing; the file keeps its formatting).")
    suspend fun translations(
        @McpDescription("Only this catalog (its name as listed, or part of it); empty for all") catalog: String = "",
        @McpDescription("To write a value: the key") key: String = "",
        @McpDescription("To write a value: the language code, as listed") language: String = "",
        @McpDescription("To write a value: the text (code for catalogs whose value is a function)") value: String = "",
    ): String = run("rn_translations", "catalog" to catalog, "key" to key, "language" to language, "value" to value)

    @McpTool(name = "rn_app_size")
    @McpDescription("Breaks down the size of a built app (APK, AAB, IPA, .app or .xcarchive) by category: code, native libraries, frameworks, JavaScript bundle, assets, resources. Without a path, the project's most recent build. Sizes in bytes, compressed and uncompressed, with the change since the platform's previous report.")
    suspend fun appSize(@McpDescription("Path of the build; empty for the most recent one") path: String = ""): String = run("rn_app_size", "path" to path)
}
