package dev.dockside.daemon.domains

import dev.dockside.bundle.BundleAnalyzer
import dev.dockside.bundle.BundleService
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.BundleAnalysis
import dev.dockside.daemon.protocol.BundleFile
import dev.dockside.daemon.protocol.BundleMore
import dev.dockside.daemon.protocol.BundlePackage
import dev.dockside.daemon.protocol.BundleProtocol
import dev.dockside.daemon.protocol.BundleResult
import dev.dockside.daemon.protocol.BundleStatus
import dev.dockside.daemon.rpc.RpcConnection
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.withIndex

/** The Ship → Bundle tab (docs/vscode/ship/bundle-analysis.md), over core [BundleService]. */
class BundleDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = BundleService.getInstance(context())
    private fun root() = context().root?.absolutePath

    override fun register(connection: RpcConnection) {
        connection.handle(BundleProtocol.analyze) {
            val service = service()
            val analysis = service.analyze()
            BundleResult(analysis?.let { wire(it, root()) }, if (analysis == null) service.status.value else null)
        }
        connection.handle(BundleProtocol.get) {
            val service = service()
            BundleResult(service.analysis.value?.let { wire(it, root()) }, service.status.value)
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = BundleService.getInstance(ctx)
        service.analysis.filterNotNull().onEach { events.send(BundleProtocol.analysis, wire(it, ctx.root?.absolutePath)) }.launchIn(ctx.scope)
        // Only changes are sent: the first value is skipped when it is the idle null. (Dropping it whatever it is would
        // lose a status set before this collector starts, such as "Run the app first", which comes at once.)
        service.status.withIndex().filter { it.index > 0 || it.value != null }
            .onEach { events.send(BundleProtocol.status, BundleStatus(it.value)) }.launchIn(ctx.scope)
    }

    companion object {
        /** Paths in the project are sent relative to [root], as the other views show them. */
        fun wire(a: BundleAnalyzer.Analysis, root: String? = null) = BundleAnalysis(a.url, a.totalBytes, a.unmappedBytes, a.packages.map { p ->
            val rest = p.files.drop(BundleProtocol.FILES)
            BundlePackage(
                name = p.name,
                bytes = p.bytes,
                fileCount = p.files.size,
                files = p.files.take(BundleProtocol.FILES).map { BundleFile(relative(it.path, root), it.bytes) },
                more = if (rest.isEmpty()) null else BundleMore(rest.size, rest.sumOf { it.bytes }),
                copies = p.copies,
                advice = p.advice,
            )
        })

        private fun relative(path: String, root: String?): String =
            if (root != null && path.startsWith("$root/")) path.substring(root.length + 1) else path
    }
}
