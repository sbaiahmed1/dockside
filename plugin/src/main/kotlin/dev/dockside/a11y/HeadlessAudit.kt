package dev.dockside.a11y

import com.intellij.ide.CliResult
import com.intellij.openapi.application.ApplicationStarter
import com.intellij.openapi.application.ex.ApplicationEx
import com.intellij.openapi.application.ex.ApplicationManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ex.ProjectManagerEx
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.project.DocksideSettings
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Path
import java.time.ZonedDateTime

/**
 * The accessibility audit from the command line, for CI:
 *
 *     webstorm dockside-a11y <project> [--platform ios|android] [--device <name or id>]
 *         [--scope screen|full|all] [--route <path>] [--preview <title>] [--out <dir>]
 *         [--metro-port <port>] [--fail-on error|warning|none]
 *
 * It runs the app on the device, audits it and writes accessibility.json, accessibility.xml (JUnit)
 * and accessibility.html to the output folder. The exit code is 1 when there are errors (with a
 * baseline in the project: new errors only), 0 otherwise, 2 for wrong arguments, 3 when the app
 * could not be audited. When the IDE is already running, the command runs in it.
 */
object HeadlessAudit {
    data class Options(
        val project: String,
        val platform: DevicePlatform? = null,
        val device: String? = null,
        val scope: String = "screen",
        val route: String? = null,
        val preview: String? = null,
        val out: String = "accessibility-report",
        val metroPort: Int? = null,
        val failOn: String = "error",
    )

    const val USAGE = "Usage: dockside-a11y <project> [--platform ios|android] [--device <name or id>] [--scope screen|full|all] " +
        "[--route <path>] [--preview <title>] [--out <dir>] [--metro-port <port>] [--fail-on error|warning|none]"

    /** The options, or null (with the reason) when the arguments are wrong. */
    fun parse(args: List<String>, currentDirectory: String? = null): Pair<Options?, String?> {
        var project: String? = null
        val values = mutableMapOf<String, String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--")) {
                val key = a.removePrefix("--").substringBefore('=')
                val value = if ('=' in a) a.substringAfter('=') else args.getOrNull(++i) ?: return null to "$a needs a value"
                values[key] = value
            } else if (project == null) {
                project = a
            } else {
                return null to "Unexpected argument: $a"
            }
            i++
        }
        val known = setOf("platform", "device", "scope", "route", "preview", "out", "metro-port", "fail-on")
        values.keys.firstOrNull { it !in known }?.let { return null to "Unknown option --$it" }
        fun resolve(path: String) = File(path).let { if (it.isAbsolute || currentDirectory == null) it else File(currentDirectory, path) }.canonicalPath
        val platform = when (values["platform"]?.lowercase()) {
            null -> null
            "ios" -> DevicePlatform.IOS
            "android" -> DevicePlatform.ANDROID
            else -> return null to "--platform is ios or android"
        }
        val scope = values["scope"]?.lowercase() ?: "screen"
        if (scope !in setOf("screen", "full", "all")) return null to "--scope is screen, full or all"
        val failOn = values["fail-on"]?.lowercase() ?: "error"
        if (failOn !in setOf("error", "warning", "none")) return null to "--fail-on is error, warning or none"
        val port = values["metro-port"]?.let { it.toIntOrNull() ?: return null to "--metro-port is a number" }
        return Options(
            project = resolve(project ?: currentDirectory ?: return null to "Name the project folder"),
            platform = platform, device = values["device"], scope = scope, route = values["route"], preview = values["preview"],
            out = resolve(values["out"] ?: "accessibility-report"), metroPort = port, failOn = failOn,
        ) to null
    }

    /** The exit code for [result]: 1 when it has issues at [failOn] or worse (only new ones against a baseline). */
    fun exitCode(result: AuditResult, comparison: Baseline.Comparison?, failOn: String): Int {
        if (failOn == "none") return 0
        val worst = if (failOn == "warning") IssueSeverity.WARNING else IssueSeverity.ERROR
        val failing = result.issues.filter { it.severity <= worst && (comparison == null || comparison.isNew(it) || it !in comparison.open) }
        return if (failing.isEmpty()) 0 else 1
    }

    /** Runs the app in [project], audits it and writes the reports; returns the exit code. */
    suspend fun run(project: Project, o: Options, log: (String) -> Unit): Int {
        val settings = DocksideSettings.getInstance(project).state
        o.metroPort?.let { settings.metroPort = it }
        dev.dockside.debugger.DebugService.getInstance(project).autoAttach = false
        val devices = DeviceManager.getInstance(project)
        devices.refresh().join()
        val candidates = devices.devices.value.filter { o.platform == null || it.platform == o.platform }
        val device = o.device?.let { wanted -> candidates.firstOrNull { it.id == wanted || it.name.equals(wanted, ignoreCase = true) } }
            ?: candidates.firstOrNull { o.device == null && it.running } ?: candidates.firstOrNull { o.device == null }
        if (device == null) {
            log("No ${o.platform?.name?.lowercase() ?: ""} device${o.device?.let { " named $it" }.orEmpty()} found.")
            return 3
        }
        log("Device: ${device.name} (${device.platform.name.lowercase()})")
        devices.select(device)
        withTimeoutOrNull(300_000) { while (devices.session.value?.status?.value !is SessionStatus.Streaming) delay(250) }
            ?: log("The device screen is not streamed: screenshots and motion checks are left out.")
        val runner = AppRunner.getInstance(project)
        log("Running the app…")
        runner.run()
        withTimeoutOrNull(45 * 60_000L) { while (runner.state.value !is RunState.Launched && runner.state.value !is RunState.Failed) delay(500) }
        (runner.state.value as? RunState.Failed)?.let {
            log("The app could not be run: $it")
            return 3
        }
        val bridge = RuntimeBridge.getInstance(project)
        val connected = withTimeoutOrNull(180_000) {
            while (runCatching { bridge.call("ping") }.getOrNull() != JsonPrimitive("pong")) delay(500)
            true
        } == true
        if (!connected) {
            log("The app did not connect to Dockside.")
            return 3
        }
        delay(3000)
        if (o.preview != null) {
            val previews = dev.dockside.preview.PreviewService.getInstance(project)
            val preview = withTimeoutOrNull(60_000) {
                var found: dev.dockside.preview.RegisteredPreview? = null
                while (found == null) {
                    found = previews.list().firstOrNull { it.title == o.preview }
                    if (found == null) delay(1000)
                }
                found
            }
            if (preview == null) {
                log("No preview named ${o.preview}.")
                return 2
            }
            previews.show(preview)
            delay(3000)
        } else if (o.route != null) {
            dev.dockside.router.RouterService.getInstance(project).open(o.route)
            delay(3000)
        }
        val a11y = AccessibilityService.getInstance(project)
        log("Auditing (${o.scope})…")
        val result = when (o.scope) {
            "full" -> a11y.fullAudit { log(it) }
            "all" -> a11y.auditAllScreens { log(it) }
            else -> a11y.audit()
        }
        if (result == null) {
            log("Nothing could be audited.")
            return 3
        }
        val comparison = a11y.baseline.value?.let { Baseline.compare(it, result) }
        val app = runner.app?.name ?: project.name
        val out = File(o.out).apply { mkdirs() }
        val now = ZonedDateTime.now()
        File(out, "accessibility.json").writeText(Exports.json(result, comparison, app, device.name, now))
        File(out, "accessibility.xml").writeText(Exports.junit(result, comparison, app, now))
        File(out, "accessibility.html").writeText(ConformanceReport.html(result, app, device.name, now, comparison))
        val counts = IssueSeverity.entries.joinToString(", ") { s -> "${result.issues.count { it.severity == s }} ${s.name.lowercase()}" }
        log("$counts${comparison?.let { " (${it.new.size} new since the baseline, ${it.fixed.size} fixed)" }.orEmpty()}")
        log("Reports: ${out.path}")
        return exitCode(result, comparison, o.failOn)
    }
}

/** `dockside-a11y`: the command-line entry (see [HeadlessAudit]). */
class DocksideAuditStarter : ApplicationStarter {
    override val isHeadless: Boolean get() = true

    // Off the UI thread: the audit waits for builds and devices.
    override val requiredModality: Int get() = ApplicationStarter.NOT_IN_EDT

    override fun main(args: List<String>) = kotlinx.coroutines.runBlocking { start(args) }

    private suspend fun start(args: List<String>) {
        val (options, problem) = HeadlessAudit.parse(args.drop(1), System.getProperty("user.dir"))
        val code = if (options == null) {
            println(problem)
            println(HeadlessAudit.USAGE)
            2
        } else {
            val project = ProjectManagerEx.getInstanceEx().openProjectAsync(Path.of(options.project), com.intellij.ide.impl.OpenProjectTask { })
            if (project == null) {
                println("Could not open ${options.project}")
                3
            } else {
                runCatching { HeadlessAudit.run(project, options) { println(it) } }.getOrElse {
                    println("The audit failed: $it")
                    3
                }
            }
        }
        ApplicationManagerEx.getApplicationEx().exit(ApplicationEx.FORCE_EXIT or ApplicationEx.EXIT_CONFIRMED, code)
    }

    override fun canProcessExternalCommandLine(): Boolean = true

    /** With the IDE already running: the audit runs there, in the project when it is open. */
    override suspend fun processExternalCommandLine(args: List<String>, currentDirectory: String?): CliResult {
        val (options, problem) = HeadlessAudit.parse(args.drop(1), currentDirectory)
        if (options == null) return CliResult(2, "$problem\n${HeadlessAudit.USAGE}")
        val project = ProjectManager.getInstance().openProjects.firstOrNull { p -> p.basePath?.let { File(it).canonicalPath } == options.project }
            ?: ProjectManagerEx.getInstanceEx().openProjectAsync(Path.of(options.project), com.intellij.ide.impl.OpenProjectTask { })
            ?: return CliResult(3, "Could not open ${options.project}")
        val output = StringBuilder()
        val code = runCatching { HeadlessAudit.run(project, options) { output.appendLine(it) } }.getOrElse {
            output.appendLine("The audit failed: $it")
            3
        }
        return CliResult(code, output.toString())
    }
}
