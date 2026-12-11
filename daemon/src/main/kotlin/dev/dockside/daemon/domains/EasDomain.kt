package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changes
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.EasAccount
import dev.dockside.daemon.protocol.EasBuild
import dev.dockside.daemon.protocol.EasBuilds
import dev.dockside.daemon.protocol.EasProfiles
import dev.dockside.daemon.protocol.EasProtocol
import dev.dockside.daemon.protocol.EasUpdate
import dev.dockside.daemon.protocol.EasUpdates
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.eas.EasService
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * The Ship → EAS tab (docs/vscode/ship/eas.md), over core [EasService]. The CLI's failures (not logged in, no EAS
 * project, …) are answers with `ok: false`, not errors; the long requests are cancelled with `$/cancelRequest`,
 * which stops the CLI.
 */
class EasDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = EasService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(EasProtocol.whoami) { EasAccount(service().whoami()) }
        connection.handle(EasProtocol.profiles) { EasProfiles(service().profiles()) }
        connection.handle(EasProtocol.builds) { p -> builds(service().builds(p.limit.coerceIn(1, 100))) }
        connection.handle(EasProtocol.updates) { p -> updates(service().updates(p.limit.coerceIn(1, 100))) }
        connection.handle(EasProtocol.startBuild) { p ->
            if (p.platform !in PLATFORMS) throw RpcException(RpcErrors.INVALID_PARAMS, "The platform is ios, android or all.")
            if (p.profile.isBlank()) throw RpcException(RpcErrors.INVALID_PARAMS, "Choose a build profile.")
            builds(service().startBuild(p.platform, p.profile.trim()))
        }
        connection.handle(EasProtocol.publishUpdate) { p ->
            if (p.branch.isBlank()) throw RpcException(RpcErrors.INVALID_PARAMS, "Name the branch to publish to.")
            updates(service().publishUpdate(p.branch.trim(), p.message))
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        EasService.getInstance(ctx).account.changes().onEach { events.send(EasProtocol.account, EasAccount(it)) }.launchIn(ctx.scope)
    }

    companion object {
        val PLATFORMS = setOf("ios", "android", "all")

        fun builds(r: EasService.Result<List<EasService.Build>>) = when (r) {
            is EasService.Result.Ok -> EasBuilds(true, r.value.map { EasBuild(it.id, it.platform, it.status, it.profile, it.appVersion, it.createdAt, it.artifact, it.error) })
            is EasService.Result.Failed -> EasBuilds(false, message = r.message)
        }

        fun updates(r: EasService.Result<List<EasService.Update>>) = when (r) {
            is EasService.Result.Ok -> EasUpdates(true, r.value.map { EasUpdate(it.id, it.group, it.branch, it.message, it.platform, it.createdAt, it.runtimeVersion) })
            is EasService.Result.Failed -> EasUpdates(false, message = r.message)
        }
    }
}
