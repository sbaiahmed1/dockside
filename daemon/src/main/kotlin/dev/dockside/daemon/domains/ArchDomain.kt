package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.ArchConfig
import dev.dockside.daemon.protocol.ArchLegacyUse
import dev.dockside.daemon.protocol.ArchLibrary
import dev.dockside.daemon.protocol.ArchProtocol
import dev.dockside.daemon.protocol.ArchReport
import dev.dockside.daemon.protocol.ArchRunning
import dev.dockside.daemon.protocol.ArchSetting
import dev.dockside.daemon.protocol.ArchUses
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.health.ArchitectureReport
import dev.dockside.health.NewArchitecture
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/** Ship → New Arch (docs/vscode/ship/new-architecture.md): the report, and the scan behind the editors' hints. */
class ArchDomain(private val context: () -> DocksideContext) : Domain {
    override fun register(connection: RpcConnection) {
        connection.handle(ArchProtocol.report) {
            val ctx = context()
            val root = (AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx))?.root
                ?: return@handle ArchReport(summary = listOf(NO_APP))
            val bridge = RuntimeBridge.getInstance(ctx)
            val info = if (bridge.client == null) null else runCatching { bridge.call("archInfo") as? JsonObject }.getOrNull()
            report(withContext(Dispatchers.IO) { ArchitectureReport.read(root, ArchitectureReport.running(info)) })
        }
        connection.handle(ArchProtocol.scanText) { p ->
            val file = File(p.path)
            if (!file.isAbsolute) throw RpcException(RpcErrors.INVALID_PARAMS, "The path must be absolute.")
            ArchUses(NewArchitecture.scan(file, p.text).map(::use))
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) = Unit

    companion object {
        const val NO_APP = "No React Native app in this project."

        fun use(u: NewArchitecture.LegacyUse) = ArchLegacyUse(u.file.absolutePath, u.line, u.column, u.api, u.message)

        fun report(r: ArchitectureReport) = ArchReport(
            running = r.running?.let { ArchRunning(it.fabric, it.turboModules, it.bridgeless, it.reactNative) },
            config = ArchConfig(r.config.reactNative, r.config.alwaysOn, r.config.settings.map { ArchSetting(it.where, it.value) }, r.config.disabledSomewhere.map { it.where }),
            libraries = r.libraries.map { ArchLibrary(it.name, it.version, it.support.name, it.support.label, it.support.ok) },
            legacyUses = r.legacyUses.map(::use),
            summary = r.summary,
        )
    }
}
