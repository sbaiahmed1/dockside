package dev.dockside.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes

/**
 * Tools for AI agents connected to the IDE's MCP server: see and drive the device, read the app's
 * logs and network traffic, inspect components and run the app. Coordinates are fractions (0..1)
 * of the screen as displayed.
 */
class DocksideMcpToolset : McpToolset {
    override fun isExperimental(): Boolean = false

    private suspend fun project(): Project = currentCoroutineContext().project

    private fun requireSession(project: Project) =
        DeviceManager.getInstance(project).session.value?.takeIf { it.status.value is SessionStatus.Streaming }
            ?: throw McpExpectedError("No device is streaming. Select a device in the Dockside tool window or call select_device.")

    @McpTool(name = "rn_list_devices")
    @McpDescription("Lists iOS simulators, Android emulators and connected physical iPhones, iPads and Android phones, marking running (or connected) ones and the selected one.")
    suspend fun listDevices(): String {
        val project = project()
        val manager = DeviceManager.getInstance(project)
        manager.refresh().join()
        val selected = manager.selected.value?.id
        return manager.devices.value.joinToString("\n") { d ->
            "${d.id}\t${d.name}\t${d.osVersion}\t${if (d.running) "running" else "off"}${if (d.id == selected) "\tselected" else ""}"
        }.ifEmpty { "No devices found." }
    }

    @McpTool(name = "rn_select_device")
    @McpDescription("Selects a device (booting it if needed) and shows it in the Dockside tool window.")
    suspend fun selectDevice(@McpDescription("Device id from rn_list_devices (simulator UDID or AVD name)") id: String): String {
        val project = project()
        val manager = DeviceManager.getInstance(project)
        val device = manager.devices.value.firstOrNull { it.id == id } ?: throw McpExpectedError("Unknown device $id")
        manager.select(device)
        val streaming = withTimeoutOrNull(5.minutes) {
            while (manager.session.value?.status?.value !is SessionStatus.Streaming) delay(300)
            true
        }
        return if (streaming == true) "Selected ${device.label}." else "Selected ${device.label}, but it is not streaming yet."
    }

    @McpTool(name = "rn_screenshot")
    @McpDescription("Saves a PNG screenshot of the device screen and returns its path (open the file to see it).")
    suspend fun screenshot(): String {
        val project = project()
        requireSession(project)
        val file = RecordingService.getInstance(project).screenshot()
        val image = javax.imageio.ImageIO.read(file)
        return "${file.absolutePath} (${image.width}x${image.height})"
    }

    @McpTool(name = "rn_tap")
    @McpDescription("Taps the device screen at a point given as fractions of its width and height.")
    suspend fun tap(@McpDescription("0 = left edge, 1 = right edge") x: Double, @McpDescription("0 = top edge, 1 = bottom edge") y: Double): String {
        val session = requireSession(project())
        val point = TouchPoint(x.coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0))
        session.touch(TouchEvent(TouchPhase.DOWN, listOf(point)))
        delay(60)
        session.touch(TouchEvent(TouchPhase.UP, listOf(point)))
        return "Tapped ($x, $y)."
    }

    @McpTool(name = "rn_swipe")
    @McpDescription("Swipes between two points (fractions of the screen). Swipe up (fromY > toY) to scroll content down.")
    suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, @McpDescription("Duration in milliseconds") durationMs: Int = 300): String {
        val session = requireSession(project())
        val steps = (durationMs / 16).coerceIn(4, 120)
        session.touch(TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(fromX, fromY))))
        for (i in 1..steps) {
            delay(16)
            val t = i.toDouble() / steps
            session.touch(TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(fromX + (toX - fromX) * t, fromY + (toY - fromY) * t))))
        }
        session.touch(TouchEvent(TouchPhase.UP, listOf(TouchPoint(toX, toY))))
        return "Swiped."
    }

    @McpTool(name = "rn_type_text")
    @McpDescription("Types text into the focused field. Use rn_press_key for Enter, Backspace, arrows.")
    suspend fun typeText(text: String): String {
        requireSession(project()).key(KeyInput.Text(text))
        return "Typed ${text.length} characters."
    }

    @McpTool(name = "rn_press_key")
    @McpDescription("Presses a special key: Enter, Escape, Backspace, Tab, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight.")
    suspend fun pressKey(key: String): String {
        val special = SpecialKey.entries.firstOrNull { it.domKey.equals(key, ignoreCase = true) } ?: throw McpExpectedError("Unknown key $key")
        requireSession(project()).key(KeyInput.Special(special))
        return "Pressed $key."
    }

    @McpTool(name = "rn_press_button")
    @McpDescription("Presses a hardware button: home, back (Android), app_switch (Android), lock, volume_up, volume_down.")
    suspend fun pressButton(button: String): String {
        val hardware = HardwareButton.entries.firstOrNull { it.name.equals(button, ignoreCase = true) } ?: throw McpExpectedError("Unknown button $button")
        val session = requireSession(project())
        if (hardware !in session.capabilities.buttons) throw McpExpectedError("$button is not available on this device.")
        session.button(hardware)
        return "Pressed $button."
    }

    @McpTool(name = "rn_run_app")
    @McpDescription("Builds (only when native code changed), installs and launches the app on the selected device, and waits for it. For an app with flavours (see rn_flavors), runs the chosen one, or the one given.")
    suspend fun runApp(
        @McpDescription("Force a native rebuild") rebuild: Boolean = false,
        @McpDescription("Flavour to run (a name from rn_flavors, e.g. int); empty for the one chosen in the IDE") flavor: String = "",
    ): String {
        val project = project()
        if (flavor.isNotBlank()) {
            try {
                dev.dockside.project.FlavorService.getInstance(project).choose(flavor)
            } catch (e: IllegalArgumentException) {
                throw McpExpectedError(e.message ?: "Unknown flavour $flavor")
            }
        }
        val runner = AppRunner.getInstance(project)
        runner.run(forceRebuild = rebuild).join()
        return when (val state = runner.state.value) {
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
            is RunState.Failed -> throw McpExpectedError("${state.message}\n${runner.lastBuildOutput.takeLast(3000)}")
            else -> state.toString()
        }
    }

    @McpTool(name = "rn_flavors")
    @McpDescription("The app's flavours (environments such as int / qua / prd, declared in app.config.ts through process.env, package.json scripts, .env.<name> files or eas.json profiles): each with its variables, the default and the one Run App uses. Give select to choose the flavour for the next runs.")
    suspend fun flavors(@McpDescription("Flavour to choose for the next runs; empty to only list them") select: String = ""): String {
        val service = dev.dockside.project.FlavorService.getInstance(project())
        if (select.isNotBlank()) {
            try {
                service.choose(select)
            } catch (e: IllegalArgumentException) {
                throw McpExpectedError(e.message ?: "Unknown flavour $select")
            }
        } else {
            service.refresh()
        }
        return dev.dockside.project.FlavorService.describe(service.flavors.value, service.selectedName.value)
    }

    @McpTool(name = "rn_reload")
    @McpDescription("Reloads the app's JavaScript.")
    suspend fun reload(): String {
        AppRunner.getInstance(project()).reload().join()
        return "Reload requested."
    }

    @McpTool(name = "rn_logs")
    @McpDescription("Returns recent JavaScript console output and uncaught errors, with source locations.")
    suspend fun logs(
        @McpDescription("Minimum level: debug, log, info, warn, error") level: String = "log",
        @McpDescription("Maximum number of entries, newest last") limit: Int = 100,
    ): String {
        val minimum = LogLevel.entries.firstOrNull { it.name.equals(level, ignoreCase = true) } ?: LogLevel.LOG
        val entries = LogService.getInstance(project()).snapshot().filter { it.level >= minimum }.takeLast(limit.coerceIn(1, 1000))
        return entries.joinToString("\n") { e ->
            val where = e.location?.let { " (${it.file}:${it.line})" }.orEmpty()
            "[${e.level}] ${e.text}$where"
        }.ifEmpty { "No log entries." }
    }

    @McpTool(name = "rn_network_requests")
    @McpDescription("Lists recent network requests made by the app.")
    suspend fun networkRequests(@McpDescription("Maximum number, newest last") limit: Int = 50): String =
        NetworkService.getInstance(project()).all().takeLast(limit.coerceIn(1, 500)).joinToString("\n") { r ->
            "${r.id}\t${r.method}\t${r.status ?: r.error ?: "pending"}\t${r.durationMillis?.let { "${it}ms" } ?: ""}\t${r.url}"
        }.ifEmpty { "No requests." }

    @McpTool(name = "rn_network_request_details")
    @McpDescription("Headers and bodies of one request from rn_network_requests.")
    suspend fun networkRequestDetails(id: String): String {
        val service = NetworkService.getInstance(project())
        val r = service.all().firstOrNull { it.id == id } ?: throw McpExpectedError("Unknown request $id")
        val body = service.loadBody(r)
        return buildString {
            appendLine("${r.method} ${r.url}")
            appendLine("Status: ${r.status ?: "-"} ${r.statusText} ${r.error.orEmpty()}")
            appendLine("Request headers: ${r.requestHeaders}")
            r.requestBody?.let { appendLine("Request body: ${it.take(20_000)}") }
            appendLine("Response headers: ${r.responseHeaders}")
            appendLine("Response body: ${body?.take(50_000) ?: "(not available)"}")
        }
    }

    @McpTool(name = "rn_inspect_at")
    @McpDescription("Finds the React components at a point of the screen (fractions) and where they are defined in the source.")
    suspend fun inspectAt(x: Double, y: Double): String {
        val inspection = InspectorService.getInstance(project()).inspectAt(TouchPoint(x, y))
            ?: throw McpExpectedError("No React component found. Is the app running in development mode?")
        return buildString {
            inspection.highlight?.let { appendLine("Bounds (fractions): x=%.3f y=%.3f w=%.3f h=%.3f".format(java.util.Locale.ROOT, it.x, it.y, it.width, it.height)) }
            inspection.components.take(15).forEach { c ->
                appendLine("${c.name}${c.location?.let { "  ${it.file}:${it.line}" }.orEmpty()}")
            }
        }
    }

    @McpTool(name = "rn_current_route")
    @McpDescription("The app's current navigation route and the known routes.")
    suspend fun currentRoute(): String {
        val router = RouterService.getInstance(project())
        router.refresh()
        delay(500)
        return "Current: ${router.current.value?.display ?: "unknown"}\nRoutes: ${router.routes.value.joinToString(", ")}"
    }

    @McpTool(name = "rn_navigate")
    @McpDescription("Navigates the app: a path like /settings (Expo Router), route names separated by /, or a full deep link URL.")
    suspend fun navigate(target: String): String {
        RouterService.getInstance(project()).open(target)
        return "Navigating to $target."
    }

    @McpTool(name = "rn_set_appearance")
    @McpDescription("Switches the device between light and dark mode.")
    suspend fun setAppearance(@McpDescription("light or dark") appearance: String): String {
        val value = Appearance.entries.firstOrNull { it.name.equals(appearance, ignoreCase = true) } ?: throw McpExpectedError("Use light or dark.")
        DeviceSettingsService.getInstance(project()).setAppearance(value)
        return "Appearance set to $appearance."
    }

    @McpTool(name = "rn_evaluate_js")
    @McpDescription("Evaluates a JavaScript expression in the running app (development builds) and returns its JSON value.")
    suspend fun evaluate(expression: String): String {
        val bridge = RuntimeBridge.getInstance(project())
        if (bridge.client == null) throw McpExpectedError("The app is not connected. Run it first.")
        return runCatching { bridge.evaluate(expression)?.toString() ?: "undefined" }
            .getOrElse { throw McpExpectedError("Evaluation failed: ${it.message}") }
    }

    @McpTool(name = "rn_accessibility_audit")
    @McpDescription("Audits the app's accessibility (EN 301 549 / WCAG) and returns the result as JSON (or JUnit XML for CI). scope: screen (the screen shown), full (also text size, dark mode, landscape, motion, Reduce Motion; takes about a minute) or all (every route). With a saved baseline, issues are marked new or open and fixed ones are listed.")
    suspend fun accessibilityAudit(
        @McpDescription("screen, full or all") scope: String = "screen",
        @McpDescription("json or junit") format: String = "json",
    ): String {
        val project = project()
        if (RuntimeBridge.getInstance(project).client == null) throw McpExpectedError("The app is not connected. Run it first.")
        val a11y = dev.dockside.a11y.AccessibilityService.getInstance(project)
        val result = when (scope.lowercase()) {
            "screen" -> a11y.audit()
            "full" -> a11y.fullAudit()
            "all" -> a11y.auditAllScreens()
            else -> throw McpExpectedError("Use scope screen, full or all.")
        } ?: throw McpExpectedError("Nothing could be audited.")
        val comparison = result.let { r -> a11y.baseline.value?.let { dev.dockside.a11y.Baseline.compare(it, r) } }
        val app = AppRunner.getInstance(project).app?.name ?: project.name
        val device = DeviceManager.getInstance(project).selected.value?.name ?: "Device"
        return when (format.lowercase()) {
            "junit", "xml" -> dev.dockside.a11y.Exports.junit(result, comparison, app)
            else -> dev.dockside.a11y.Exports.json(result, comparison, app, device)
        }
    }

    @McpTool(name = "rn_release_checks")
    @McpDescription("Checks the app before a store release and returns the findings, worst first. kind: store (privacy manifest, permission texts, icons, launch screens, versions, unused permissions, target SDK, signing) or security (secrets in the app and its production bundle, tokens in Async Storage / MMKV, plain-HTTP configuration and traffic; the running app is checked too). Each line: severity, area, platform, title, detail, file:line.")
    suspend fun releaseChecks(@McpDescription("store or security") kind: String = "store"): String {
        val service = dev.dockside.release.ReleaseService.getInstance(project())
        val checks = when (kind.lowercase()) {
            "store" -> service.storeChecks()
            "security" -> service.securityChecks()
            else -> throw McpExpectedError("Use kind store or security.")
        } ?: throw McpExpectedError("No React Native app in this project.")
        val lines = checks.findings.map { f ->
            listOf(f.severity.name, f.area, f.platform.label, f.title, f.detail, f.file?.let { "${it.path}${if (f.line > 0) ":${f.line}" else ""}" }.orEmpty()).joinToString("\t")
        }
        return (checks.notes + lines).joinToString("\n").ifEmpty { "Nothing to report." }
    }

    @McpTool(name = "rn_translations")
    @McpDescription("The app's translation files (JSON catalogs such as i18next, catalogs written in TypeScript/JavaScript as one object per language, iOS .strings, Android strings.xml) and what needs fixing: keys missing in a language, empty values, values left as in the source language, placeholders that differ from the source, and keys no code uses. One line per problem: catalog, key, language, problem, value, source value, file:line. With catalog and key and language and value, writes that translation instead (added when missing; the file keeps its formatting).")
    suspend fun translations(
        @McpDescription("Only this catalog (its name as listed, or part of it); empty for all") catalog: String = "",
        @McpDescription("To write a value: the key") key: String = "",
        @McpDescription("To write a value: the language code, as listed") language: String = "",
        @McpDescription("To write a value: the text (code for catalogs whose value is a function)") value: String = "",
    ): String {
        val service = dev.dockside.l10n.TranslationService.getInstance(project())
        val state = service.scan() ?: throw McpExpectedError("No React Native app in this project.")
        val catalogs = state.catalogs.filter { catalog.isBlank() || catalog.lowercase() in it.name.lowercase() }
        if (key.isNotBlank()) {
            val c = catalogs.singleOrNull() ?: throw McpExpectedError("Name one catalog: ${catalogs.joinToString { it.name }.ifEmpty { "none matches" }}")
            if (c.language(language) == null) throw McpExpectedError("${c.name} has no language \"$language\": ${c.languages.joinToString { it.code }}")
            val raw = c.format == dev.dockside.l10n.Translations.Format.CODE &&
                (c.language(language)?.entries?.get(key) ?: c.sourceLanguage?.entries?.get(key))?.kind == dev.dockside.l10n.Translations.Kind.CODE
            if (!service.setValue(c.id, language, key, value, raw)) throw McpExpectedError("Could not write $key ($language).")
            return "Wrote $key ($language) in ${c.language(language)!!.file.path}."
        }
        if (catalogs.isEmpty()) return "No translation catalogs found."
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
        return out.toString().trimEnd()
    }

    @McpTool(name = "rn_app_size")
    @McpDescription("Breaks down the size of a built app (APK, AAB, IPA, .app or .xcarchive) by category: code, native libraries, frameworks, JavaScript bundle, assets, resources. Without a path, the project's most recent build. Sizes in bytes, compressed and uncompressed, with the change since the platform's previous report.")
    suspend fun appSize(@McpDescription("Path of the build; empty for the most recent one") path: String = ""): String {
        val service = dev.dockside.release.ReleaseService.getInstance(project())
        val file = path.takeIf { it.isNotBlank() }?.let { java.io.File(it) } ?: service.builds().firstOrNull()
            ?: throw McpExpectedError("No build found: pass the path of an APK, AAB, IPA, .app or .xcarchive.")
        if (!file.exists()) throw McpExpectedError("$path does not exist.")
        val result = runCatching { service.analyzeSize(file) }.getOrElse { throw McpExpectedError(it.message ?: "The build could not be read.") }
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
        return out.toString()
    }
}
