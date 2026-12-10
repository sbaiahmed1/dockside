package dev.dockside.daemon.domains

import dev.dockside.a11y.A11yIssue
import dev.dockside.a11y.AccessibilityService
import dev.dockside.a11y.AuditResult
import dev.dockside.a11y.Baseline
import dev.dockside.a11y.ConformanceReport
import dev.dockside.a11y.Exports
import dev.dockside.a11y.IssueSeverity
import dev.dockside.a11y.NativeStatus
import dev.dockside.a11y.StandardReference
import dev.dockside.components.ComponentTreeService
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.A11yAudited
import dev.dockside.daemon.protocol.A11yBaselineSaved
import dev.dockside.daemon.protocol.A11yBox
import dev.dockside.daemon.protocol.A11yComparison
import dev.dockside.daemon.protocol.A11yExported
import dev.dockside.daemon.protocol.A11yFocusStop
import dev.dockside.daemon.protocol.A11yIssueItem
import dev.dockside.daemon.protocol.A11yLocation
import dev.dockside.daemon.protocol.A11yLocations
import dev.dockside.daemon.protocol.A11yNativeRow
import dev.dockside.daemon.protocol.A11yOpened
import dev.dockside.daemon.protocol.A11yOutline
import dev.dockside.daemon.protocol.A11yProtocol
import dev.dockside.daemon.protocol.A11yReference
import dev.dockside.daemon.protocol.A11yReferences
import dev.dockside.daemon.protocol.A11yResult
import dev.dockside.daemon.protocol.A11yScreen
import dev.dockside.daemon.protocol.A11yState
import dev.dockside.daemon.protocol.A11yTask
import dev.dockside.daemon.protocol.Rect
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.project.AppRunner
import dev.dockside.router.RouterService
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.io.File

/**
 * The accessibility audit (requests `a11y.…`; events `a11y/result`, `a11y/locations`, `a11y/outline`, `a11y/task`).
 * One audit runs at a time; `a11y.cancel` ends it, and a full audit puts the device's settings back.
 */
class A11yDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = AccessibilityService.getInstance(context())

    private var events: EventHub? = null

    @Volatile
    private var task: Deferred<Result<AuditResult?>>? = null

    @Volatile
    private var progress = A11yTask()

    override fun register(connection: RpcConnection) {
        connection.handle(A11yProtocol.get) { state() }
        connection.handle(A11yProtocol.audit) { p ->
            if (RuntimeBridge.getInstance(context()).client == null) return@handle A11yAudited(message = "The app is not connected. Run it first.")
            val name = when (p.scope) {
                "full" -> "Full audit"
                "all" -> "Audit every screen"
                "screen" -> "Audit"
                else -> throw RpcException(RpcErrors.INVALID_PARAMS, "Unknown scope ${p.scope}: screen, full or all.")
            }
            val steps = p.steps?.toSet()
            val result = long(name) { report ->
                when (p.scope) {
                    "full" -> service().fullAudit(steps, report)
                    "all" -> service().auditAllScreens(report)
                    else -> service().audit()
                }
            }
            when {
                result == null -> A11yAudited(stopped = true)
                result.getOrNull() == null -> A11yAudited(
                    message = if (p.scope == "all") "No screen could be audited. Run the app first; screens are found from Expo Router files or React Navigation."
                    else "The app is not connected. Run it first.",
                )
                else -> A11yAudited(state().result)
            }
        }
        connection.handle(A11yProtocol.cancel) {
            task?.cancel()
            Empty
        }
        connection.handle(A11yProtocol.getTask) { progress }
        connection.handle(A11yProtocol.show) { p ->
            val ctx = context()
            val tree = ComponentTreeService.getInstance(ctx)
            val result = service().result.value ?: return@handle Empty
            p.issue?.let { i ->
                val issue = result.issues.getOrNull(i) ?: return@handle Empty
                val router = RouterService.getInstance(ctx)
                val screen = issue.screen
                if (screen != null && router.current.value?.display != screen) {
                    // Found on another screen: open it first, so the outline lands on the right element.
                    router.open(screen)
                    ctx.scope.launch {
                        delay(1500)
                        tree.showRect(issue.frame)
                    }
                } else {
                    tree.showRect(issue.frame)
                }
            }
            p.stop?.let { i -> tree.showRect(result.focus.getOrNull(i)?.frame) }
            p.native?.let { i -> tree.showRect(nativeRows(result).getOrNull(i)?.second) }
            Empty
        }
        connection.handle(A11yProtocol.open) { p ->
            val result = service().result.value ?: return@handle A11yOpened(false, "Run an audit first.")
            p.issue?.let { i ->
                val issue = result.issues.getOrNull(i) ?: return@handle A11yOpened(false, "This issue is no longer in the result: run the audit again.")
                return@handle if (service().open(issue)) A11yOpened(true) else A11yOpened(false, "No source location in this project for ${issue.component}.")
            }
            p.stop?.let { i ->
                val stop = result.focus.getOrNull(i) ?: return@handle A11yOpened(false, "This stop is no longer in the result: run the audit again.")
                return@handle if (service().open(stop)) A11yOpened(true) else A11yOpened(false, "No source location in this project for ${stop.component}.")
            }
            A11yOpened(false, "Name an issue or a focus stop.")
        }
        connection.handle(A11yProtocol.setOutlined) { p ->
            service().setOutlined(p.on)
            Empty
        }
        connection.handle(A11yProtocol.saveBaseline) { A11yBaselineSaved(service().saveBaseline()?.path) }
        connection.handle(A11yProtocol.export) { p ->
            val result = service().result.value ?: throw RpcException(RpcErrors.INVALID_REQUEST, "Run an audit first (Audit Every Screen covers the whole app).")
            val target = File(p.path)
            val format = (p.format ?: target.extension).lowercase().let { if (it in setOf("json", "xml")) it else "html" }
            val ctx = context()
            val device = DeviceManager.getInstance(ctx).selected.value?.name ?: "Device"
            val app = AppRunner.getInstance(ctx).app?.name ?: ctx.name
            // Compared now: the comparison shown can lag a result that just arrived.
            val comparison = service().baseline.value?.let { Baseline.compare(it, result) }
            target.absoluteFile.parentFile?.mkdirs()
            target.writeText(
                when (format) {
                    "json" -> Exports.json(result, comparison, app, device)
                    "xml" -> Exports.junit(result, comparison, app)
                    else -> ConformanceReport.html(result, app, device, comparison = comparison)
                },
            )
            A11yExported(target.path, format)
        }
        connection.handle(A11yProtocol.locations) { locations() }
        connection.handle(A11yProtocol.references) { p ->
            A11yReferences(p.rules.map { rule -> StandardReference.of(rule).let { A11yReference(rule, it.short, it.description) } })
        }
    }

    /** Runs [block] as the one audit; null when it was cancelled. It runs in the project's scope, so the device is put back. */
    private suspend fun long(name: String, block: suspend (report: (String) -> Unit) -> AuditResult?): Result<AuditResult?>? {
        val ctx = context()
        val job = synchronized(this) {
            if (task?.isActive == true) throw RpcException(RpcErrors.INVALID_REQUEST, "${progress.task ?: "An audit"} is running: cancel it first.")
            ctx.scope.async { runCatching { block { text -> report(name, text) } } }.also { task = it }
        }
        report(name, "Checking…")
        try {
            job.join()
        } finally {
            report(null, null)
        }
        if (job.isCancelled) return null
        val result = job.await()
        result.exceptionOrNull()?.let { e ->
            if (e is kotlinx.coroutines.CancellationException) return null
            throw RpcException(RpcErrors.INTERNAL_ERROR, "$name failed: ${e.message ?: e.javaClass.simpleName}")
        }
        return result
    }

    private fun report(name: String?, text: String?) {
        progress = A11yTask(name, text)
        events?.send(A11yProtocol.task, progress)
    }

    private fun state(): A11yState {
        val s = service()
        return A11yState(s.result.value?.let { of(it, s.comparison.value) }, s.outlined.value, s.baseline.value != null)
    }

    private fun locations(): A11yLocations {
        val result = service().result.value
        val located = service().locations.value.mapNotNull { (issue, frame) ->
            val index = result?.issues?.indexOf(issue)?.takeIf { it >= 0 } ?: return@mapNotNull null
            A11yLocation(frame.file, frame.line, index, issue.rule, severity(issue.severity), issue.title, issue.message, issue.reference.short)
        }
        // Configuration issues (app.json, manifests) carry their own file.
        val configured = result?.issues.orEmpty().withIndex().filter { it.value.file != null && it.value.line > 0 }.map { (i, issue) ->
            A11yLocation(issue.file!!.path, issue.line, i, issue.rule, severity(issue.severity), issue.title, issue.message, issue.reference.short)
        }
        return A11yLocations(located + configured)
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        this.events = events
        val a11y = AccessibilityService.getInstance(ctx)
        combine(a11y.result, a11y.comparison, a11y.outlined, a11y.baseline) { _, _, _, _ -> state() }
            .onEach { events.send(A11yProtocol.result, it) }.launchIn(ctx.scope)
        a11y.locations.onEach { events.send(A11yProtocol.locationsChanged, locations()) }.launchIn(ctx.scope)
        combine(a11y.outlined, a11y.result) { on, result ->
            A11yOutline(on, if (!on) emptyList() else result?.issues.orEmpty().mapNotNull { i -> i.frame?.let { A11yBox(Rect.of(it), severity(i.severity)) } })
        }.onEach { events.send(A11yProtocol.outline, it) }.launchIn(ctx.scope)
        // A result belongs to the app that was audited: gone with it (as in the plugin's panel).
        RuntimeBridge.getInstance(ctx).state.onEach { if (it !is BridgeState.Connected && task?.isActive != true) a11y.clear() }.launchIn(ctx.scope)
    }

    internal companion object {
        fun severity(s: IssueSeverity) = s.name.lowercase()

        fun of(r: AuditResult, comparison: Baseline.Comparison?) = A11yResult(
            issues = r.issues.mapIndexed { i, issue -> item(i, issue, comparison) },
            focus = r.focus.mapIndexed { i, s -> A11yFocusStop(i, s.order, s.announcement, s.component, s.element, s.frame?.let(Rect::of)) },
            native = r.native?.let { nativeRows(r).map { (row, frame) -> row.copy(frame = frame?.let(Rect::of)) } },
            nativeOnly = r.native?.elements?.count { it.second == NativeStatus.NATIVE_ONLY } ?: 0,
            checked = r.checked,
            platform = if (r.platform == DevicePlatform.ANDROID) "android" else "ios",
            screenReader = r.screenReader,
            full = r.full,
            screenName = r.screenName,
            screens = r.screens.map { A11yScreen(it.screen, it.result != null, it.result?.issues?.size ?: 0, it.note) },
            comparison = comparison?.let { A11yComparison(it.saved.savedAt, it.new.size, it.fixed.size, it.open.size) },
        )

        fun item(i: Int, issue: A11yIssue, comparison: Baseline.Comparison?) = A11yIssueItem(
            index = i,
            rule = issue.rule,
            severity = severity(issue.severity),
            title = issue.title,
            message = issue.message,
            component = issue.component,
            element = issue.element,
            reference = issue.reference.short,
            standard = issue.reference.description,
            frame = issue.frame?.let(Rect::of),
            screen = issue.screen,
            file = issue.file?.path,
            line = issue.line.takeIf { issue.file != null && it > 0 },
            isNew = comparison?.isNew(issue) == true,
        )

        /** The native tree's rows (as the plugin's Native tree tab), with their frames. */
        fun nativeRows(r: AuditResult): List<Pair<A11yNativeRow, dev.dockside.inspector.NormalizedRect?>> {
            val n = r.native ?: return emptyList()
            return n.elements.map { (el, status) ->
                val text = listOf(el.label.ifBlank { "(no name)" }, el.value).filter { it.isNotBlank() }.joinToString(", ") + if (el.selected) ", selected" else ""
                A11yNativeRow(el.role, text, status.text) to el.frame
            } + n.notExposed.map { A11yNativeRow(it.role ?: it.element, it.announcement, "Expected, not exposed") to it.frame }
        }
    }
}
