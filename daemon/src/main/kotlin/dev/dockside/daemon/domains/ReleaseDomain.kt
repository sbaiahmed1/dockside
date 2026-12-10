package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.FindingPlatform
import dev.dockside.daemon.protocol.FindingSeverity
import dev.dockside.daemon.protocol.ReleaseChecks
import dev.dockside.daemon.protocol.ReleaseFinding
import dev.dockside.daemon.protocol.ReleaseProtocol
import dev.dockside.daemon.protocol.ReleaseStatus
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.release.Finding
import dev.dockside.release.ReleaseService
import dev.dockside.release.sortedForDisplay
import dev.dockside.release.summary
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** The Ship → Release tab's checks (docs/vscode/ship/store-checks.md), over core [ReleaseService]. */
class ReleaseDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = ReleaseService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(ReleaseProtocol.storeChecks) {
            val checks = runCatching { service().storeChecks() }
                .getOrElse { return@handle ReleaseChecks(error = "The checks failed: ${it.message ?: it.javaClass.simpleName}") }
            checks?.let(::wire) ?: ReleaseChecks(error = NO_APP)
        }
        connection.handle(ReleaseProtocol.getStoreChecks) { service().store.value?.let(::wire) ?: ReleaseChecks() }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = ReleaseService.getInstance(ctx)
        service.store.filterNotNull().onEach { events.send(ReleaseProtocol.storeChecked, wire(it)) }.launchIn(ctx.scope)
        // The first value is the idle null: only changes are sent.
        service.status.drop(1).onEach { events.send(ReleaseProtocol.status, ReleaseStatus(it)) }.launchIn(ctx.scope)
    }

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
    }
}
