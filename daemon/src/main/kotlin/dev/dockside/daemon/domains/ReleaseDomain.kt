package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changes
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.AppSizeBuild
import dev.dockside.daemon.protocol.AppSizeBuilds
import dev.dockside.daemon.protocol.AppSizeCategory
import dev.dockside.daemon.protocol.AppSizeFact
import dev.dockside.daemon.protocol.AppSizeItem
import dev.dockside.daemon.protocol.AppSizeKind
import dev.dockside.daemon.protocol.AppSizeMore
import dev.dockside.daemon.protocol.AppSizeProtocol
import dev.dockside.daemon.protocol.AppSizeReport
import dev.dockside.daemon.protocol.AppSizeResult
import dev.dockside.daemon.protocol.AppSizeSnapshot
import dev.dockside.daemon.protocol.FindingPlatform
import dev.dockside.daemon.protocol.FindingSeverity
import dev.dockside.daemon.protocol.ReleaseChecks
import dev.dockside.daemon.protocol.ReleaseFinding
import dev.dockside.daemon.protocol.ReleaseProtocol
import dev.dockside.daemon.protocol.ReleaseStatus
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.release.AppSize
import dev.dockside.release.Finding
import dev.dockside.release.ReleaseService
import dev.dockside.release.sortedForDisplay
import dev.dockside.release.summary
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.io.File

/**
 * The Ship → Release tab's checks and app size (docs/vscode/ship/store-checks.md, security-checks.md, app-size.md),
 * over core [ReleaseService].
 */
class ReleaseDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = ReleaseService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(ReleaseProtocol.storeChecks) { run { service().storeChecks() } }
        connection.handle(ReleaseProtocol.getStoreChecks) { service().store.value?.let(::wire) ?: ReleaseChecks() }
        connection.handle(ReleaseProtocol.securityChecks) { run { service().securityChecks() } }
        connection.handle(ReleaseProtocol.getSecurityChecks) { service().security.value?.let(::wire) ?: ReleaseChecks() }
        connection.handle(ReleaseProtocol.getStatus) { ReleaseStatus(service().status.value) }
        connection.handle(AppSizeProtocol.builds) {
            AppSizeBuilds(service().builds().mapNotNull { f -> AppSize.kindOf(f)?.let { AppSizeBuild(f.absolutePath, wire(it), f.lastModified()) } })
        }
        connection.handle(AppSizeProtocol.analyze) { p ->
            val file = File(p.path)
            if (!file.exists()) AppSizeResult(error = "${file.name} does not exist.")
            else runCatching { service().analyzeSize(file) }.fold(
                onSuccess = ::wire,
                onFailure = { AppSizeResult(error = it.takeIf { e -> e is IllegalArgumentException }?.message ?: "${file.name} could not be read: ${it.message ?: it.javaClass.simpleName}") },
            )
        }
        connection.handle(AppSizeProtocol.get) { service().size.value?.let(::wire) ?: AppSizeResult() }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = ReleaseService.getInstance(ctx)
        service.store.filterNotNull().onEach { events.send(ReleaseProtocol.storeChecked, wire(it)) }.launchIn(ctx.scope)
        service.security.filterNotNull().onEach { events.send(ReleaseProtocol.securityChecked, wire(it)) }.launchIn(ctx.scope)
        service.size.filterNotNull().onEach { events.send(AppSizeProtocol.result, wire(it)) }.launchIn(ctx.scope)
        // The first value is the idle null: only changes are sent.
        service.status.changes().onEach { events.send(ReleaseProtocol.status, ReleaseStatus(it)) }.launchIn(ctx.scope)
    }

    private suspend fun run(checks: suspend () -> ReleaseService.Checks?): ReleaseChecks =
        runCatching { checks() }.fold(
            onSuccess = { it?.let(::wire) ?: ReleaseChecks(error = NO_APP) },
            onFailure = { ReleaseChecks(error = "The checks failed: ${it.message ?: it.javaClass.simpleName}") },
        )

    companion object {
        const val NO_APP = "No React Native app in this project."

        /** In the order and with the summary both IDEs show. */
        fun wire(checks: ReleaseService.Checks): ReleaseChecks = ReleaseChecks(
            findings = checks.findings.sortedForDisplay().map(::wire),
            notes = checks.notes,
            summary = checks.findings.summary(),
        )

        fun wire(f: Finding): ReleaseFinding = ReleaseFinding(
            severity = when (f.severity) {
                Finding.Severity.ERROR -> FindingSeverity.ERROR
                Finding.Severity.WARNING -> FindingSeverity.WARNING
                Finding.Severity.INFO -> FindingSeverity.INFO
                Finding.Severity.OK -> FindingSeverity.OK
            },
            area = f.area,
            platform = when (f.platform) {
                Finding.Platform.IOS -> FindingPlatform.IOS
                Finding.Platform.ANDROID -> FindingPlatform.ANDROID
                Finding.Platform.BOTH -> FindingPlatform.BOTH
            },
            title = f.title,
            detail = f.detail,
            file = f.file?.absolutePath,
            line = f.line,
        )

        fun wire(kind: AppSize.Kind): AppSizeKind = when (kind) {
            AppSize.Kind.APK -> AppSizeKind.APK
            AppSize.Kind.AAB -> AppSizeKind.AAB
            AppSize.Kind.IPA -> AppSizeKind.IPA
            AppSize.Kind.APP -> AppSizeKind.APP
            AppSize.Kind.XCARCHIVE -> AppSizeKind.XCARCHIVE
        }

        /** A category's first [AppSizeProtocol.ITEMS] files, the rest summed, as the plugin's tree shows them. */
        fun wire(r: ReleaseService.SizeResult): AppSizeResult = AppSizeResult(
            report = r.report.let { report ->
                AppSizeReport(
                    path = report.file.absolutePath,
                    kind = wire(report.kind),
                    kindLabel = report.kind.label,
                    compressed = report.compressed,
                    raw = report.raw,
                    download = report.download,
                    categories = report.categories.map { c ->
                        val rest = c.items.drop(AppSizeProtocol.ITEMS)
                        AppSizeCategory(
                            name = c.name, compressed = c.compressed, raw = c.raw,
                            items = c.items.take(AppSizeProtocol.ITEMS).map { AppSizeItem(it.path, it.compressed, it.raw) },
                            more = rest.takeIf { it.isNotEmpty() }?.let { AppSizeMore(it.size, it.sumOf { i -> i.compressed }, it.sumOf { i -> i.raw }) },
                        )
                    },
                    notes = report.notes,
                    facts = report.facts.map { (name, value) -> AppSizeFact(name, value) },
                )
            },
            previous = r.previous?.let { AppSizeSnapshot(it.file, it.time, it.compressed, it.raw, it.categories) },
        )
    }
}
