package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changes
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.HealthApplyResult
import dev.dockside.daemon.protocol.HealthChange
import dev.dockside.daemon.protocol.HealthDoctor
import dev.dockside.daemon.protocol.HealthIssue
import dev.dockside.daemon.protocol.HealthIssues
import dev.dockside.daemon.protocol.HealthOutput
import dev.dockside.daemon.protocol.HealthPlan
import dev.dockside.daemon.protocol.HealthProtocol
import dev.dockside.daemon.protocol.HealthState
import dev.dockside.daemon.protocol.HealthTarget
import dev.dockside.daemon.protocol.HealthTargets
import dev.dockside.daemon.protocol.HealthText
import dev.dockside.daemon.protocol.HealthUpgrade
import dev.dockside.daemon.protocol.HealthVersions
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.health.HealthService
import dev.dockside.health.HealthService.Doctor
import dev.dockside.health.HealthService.Targets
import dev.dockside.health.HealthService.Upgrade
import dev.dockside.health.ProjectHealth
import dev.dockside.health.UpgradeAssistant
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The Ship → Health tab and the editors' project diagnostics (docs/vscode/ship/expo-health-upgrade.md), over core
 * [HealthService] and [ProjectHealth]. Expo Doctor, the version check and the plan run in the background and come
 * as events; Apply writes package.json through the editor (one undoable edit, saved) before installing.
 */
class HealthDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = HealthService.getInstance(context())

    private fun appRoot(): File? = context().let { (AppRunner.getInstance(it).app ?: RnProjectDetector.detect(it))?.root }

    override fun register(connection: RpcConnection) {
        connection.handle(HealthProtocol.get) {
            val s = service()
            HealthState(versions(s), doctor(s.doctor.value), targets(s.targets.value), upgrade(s.upgrade.value), s.output.value)
        }
        connection.handle(HealthProtocol.check) { p ->
            val root = p.root?.let { File(it) } ?: appRoot() ?: return@handle HealthIssues(emptyList())
            if (!root.isAbsolute) throw RpcException(RpcErrors.INVALID_PARAMS, "The folder must be an absolute path.")
            // Only Expo apps: the checks compare with the SDK in node_modules.
            if (!File(root, "package.json").isFile || !File(root, "node_modules/expo/package.json").isFile) return@handle HealthIssues(emptyList())
            withContext(Dispatchers.IO) { issues(ProjectHealth.check(root, p.packageJson, p.appJson)) }
        }
        connection.handle(HealthProtocol.versions) { versions(service()) }
        connection.handle(HealthProtocol.runDoctor) { service().runDoctor(); Empty }
        connection.handle(HealthProtocol.checkVersions) { service().checkVersions(); Empty }
        connection.handle(HealthProtocol.plan) { p ->
            val loaded = service().targets.value as? Targets.Loaded
                ?: throw RpcException(RpcErrors.INVALID_PARAMS, "Check for newer versions first.")
            // The target goes into URLs and package.json: only a version from the list.
            if (loaded.targets.none { it.version == p.target }) throw RpcException(RpcErrors.INVALID_PARAMS, "${p.target} is not one of the newer versions found.")
            service().plan(p.target)
            Empty
        }
        connection.handle(HealthProtocol.cancelPlan) { service().cancelPlan(); Empty }
        connection.handle(HealthProtocol.applied) { p ->
            HealthText((service().upgrade.value as? Upgrade.Ready)?.plan?.let { UpgradeAssistant.applied(p.packageJson, it) })
        }
        connection.handle(HealthProtocol.nativeDiff) { HealthText(planOf(service().upgrade.value)?.nativeDiff) }
        connection.handle(HealthProtocol.apply) {
            val ready = service().upgrade.value as? Upgrade.Ready
                ?: return@handle HealthApplyResult(false, "Review an upgrade first: there is no plan to apply.")
            service().apply(ready.plan)
            HealthApplyResult(true)
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val s = HealthService.getInstance(ctx)
        s.doctor.changes().onEach { events.send(HealthProtocol.doctor, doctor(it)) }.launchIn(ctx.scope)
        s.targets.changes().onEach { events.send(HealthProtocol.targets, targets(it)) }.launchIn(ctx.scope)
        s.upgrade.changes().onEach { events.send(HealthProtocol.upgrade, upgrade(it)) }.launchIn(ctx.scope)
        var sent = s.output.value
        s.output.changes().onEach { text ->
            val chunk = if (text.startsWith(sent)) HealthOutput(text.substring(sent.length)) else HealthOutput(text, reset = true)
            sent = text
            if (chunk.text.isNotEmpty() || chunk.reset) events.send(HealthProtocol.installOutput, chunk)
        }.launchIn(ctx.scope)
    }

    companion object {
        fun versions(s: HealthService) = s.versions().let { HealthVersions(it?.expo, it?.reactNative) }

        fun issues(list: List<ProjectHealth.Issue>) = HealthIssues(list.map {
            val kind = when (it.kind) {
                ProjectHealth.Kind.VERSION -> "version"
                ProjectHealth.Kind.PLUGIN_MISSING -> "pluginMissing"
                ProjectHealth.Kind.PLUGIN_NOT_LISTED -> "pluginNotListed"
            }
            HealthIssue(kind, it.file.path, it.key, it.message, it.expected, it.error)
        })

        fun doctor(d: Doctor) = when (d) {
            Doctor.Idle -> HealthDoctor("idle")
            Doctor.Running -> HealthDoctor("running")
            Doctor.NotExpo -> HealthDoctor("notExpo")
            is Doctor.Done -> HealthDoctor("done", d.report.exitCode, d.report.passed, d.report.summary, d.report.output)
        }

        fun targets(t: Targets) = when (t) {
            Targets.Idle -> HealthTargets("idle")
            Targets.Loading -> HealthTargets("loading")
            is Targets.Loaded -> HealthTargets("loaded", t.expo, t.current, t.targets.map { HealthTarget(it.version, it.series, it.recommended, it.latest, it.reactNative) })
            is Targets.Failed -> HealthTargets("failed", message = t.message)
        }

        private fun planOf(u: Upgrade): UpgradeAssistant.Plan? = when (u) {
            is Upgrade.Ready -> u.plan
            is Upgrade.Installing -> u.plan
            is Upgrade.Installed -> u.plan
            else -> null
        }

        private fun plan(p: UpgradeAssistant.Plan) = HealthPlan(p.target, p.changes.map { HealthChange(it.name, it.from, it.to) }, p.notes, p.nativeDiffUrl)

        fun upgrade(u: Upgrade) = when (u) {
            Upgrade.None -> HealthUpgrade("none")
            is Upgrade.Planning -> HealthUpgrade("planning", target = u.target)
            is Upgrade.Ready -> HealthUpgrade("ready", u.plan.target, plan(u.plan), u.expo)
            is Upgrade.Installing -> HealthUpgrade("installing", u.plan.target, plan(u.plan))
            is Upgrade.Installed -> HealthUpgrade("installed", u.plan.target, plan(u.plan), ok = u.ok)
            is Upgrade.Failed -> HealthUpgrade("failed", message = u.message)
        }
    }
}
