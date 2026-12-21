package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.CurlCommand
import dev.dockside.daemon.protocol.DraftOf
import dev.dockside.daemon.protocol.HandledRequest
import dev.dockside.daemon.protocol.HeldRequest
import dev.dockside.daemon.protocol.InitiatorFrame
import dev.dockside.daemon.protocol.NetworkLab
import dev.dockside.daemon.protocol.NetworkProfile
import dev.dockside.daemon.protocol.NetworkProtocol
import dev.dockside.daemon.protocol.NetworkRule
import dev.dockside.daemon.protocol.RequestDetails
import dev.dockside.daemon.protocol.RequestDraft
import dev.dockside.daemon.protocol.RequestList
import dev.dockside.daemon.protocol.RequestSummary
import dev.dockside.daemon.protocol.ResendResult
import dev.dockside.daemon.protocol.ResponseBody
import dev.dockside.daemon.protocol.WsMessage
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.network.NetworkLabService
import dev.dockside.network.NetworkRequest
import dev.dockside.network.NetworkService
import dev.dockside.network.RequestReplay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** The app's network traffic and the network lab (requests `network.…`, events `network/…`). */
class NetworkDomain(private val context: () -> DocksideContext) : Domain {
    private fun network() = NetworkService.getInstance(context())
    private fun lab() = NetworkLabService.getInstance(context())

    private fun request(id: String): NetworkRequest =
        network().all().lastOrNull { it.id == id } ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No request $id: it was cleared or dropped.")

    override fun register(connection: RpcConnection) {
        connection.handle(NetworkProtocol.list) { RequestList(network().all().map(RequestSummary::of), network().source) }
        connection.handle(NetworkProtocol.details) { p ->
            val r = request(p.id)
            RequestDetails(
                request = RequestSummary.of(r),
                requestHeaders = r.requestHeaders.map { listOf(it.key, it.value) },
                responseHeaders = r.responseHeaders.map { listOf(it.key, it.value) },
                requestBody = r.requestBody,
                messages = synchronized(r.frames) { r.frames.map { WsMessage(it.sent, it.data, it.time) } },
                bodyDropped = r.bodyDropped,
                initiator = r.initiator.map { InitiatorFrame(it.functionName, it.file, it.line, it.column, it.isProjectSource) },
            )
        }
        connection.handle(NetworkProtocol.body) { p ->
            val r = request(p.id)
            val body = network().loadBody(r)
            ResponseBody(body, r.responseBodyBase64, dropped = body == null && r.bodyDropped)
        }
        connection.handle(NetworkProtocol.clear) {
            network().clear()
            Empty
        }
        connection.handle(NetworkProtocol.getLab) { labState(lab()) }
        connection.handle(NetworkProtocol.setProfile) { p ->
            lab().setProfile(p.profile.core)
            lab().push() // answered once the app routes through the proxy (or stops)
            Empty
        }
        connection.handle(NetworkProtocol.setLoss) { p ->
            lab().setLoss(p.percent)
            lab().push() // answered once the app routes through the proxy (or stops)
            Empty
        }
        connection.handle(NetworkProtocol.setRules) { p ->
            lab().setRules(p.rules.map(NetworkRule::toCore))
            lab().push() // answered once the app routes through the proxy (or stops)
            Empty
        }
        connection.handle(NetworkProtocol.release) { p ->
            val held = lab().paused.value.firstOrNull { it.id == p.id }
                ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No request is held as ${p.id}: it was released or timed out.")
            lab().release(held, p.proceed)
            Empty
        }
        connection.handle(NetworkProtocol.draft) { p -> DraftOf(RequestDraft.of(RequestReplay.draft(request(p.id)))) }
        connection.handle(NetworkProtocol.curl) { p -> CurlCommand(RequestReplay.curl(p.draft.toCore())) }
        connection.handle(NetworkProtocol.resend) { p -> ResendResult(RequestReplay.send(context(), p.draft.toCore())) }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val network = NetworkService.getInstance(ctx)
        val lab = NetworkLabService.getInstance(ctx)
        val send = events.batch(ctx.scope, NetworkProtocol.requests)
        network.changes.onEach { if (it == null) events.send(NetworkProtocol.cleared, Empty) else send(RequestSummary.of(it)) }.launchIn(ctx.scope)
        combine(lab.profile, lab.loss, lab.rules, lab.paused, lab.handled) { _, _, _, _, _ -> labState(lab) }
            .onEach { events.send(NetworkProtocol.lab, it) }.launchIn(ctx.scope)
    }

    private fun labState(lab: NetworkLabService) = NetworkLab(
        profile = NetworkProfile.of(lab.profile.value),
        profileLabel = lab.profile.value.label,
        loss = lab.loss.value,
        rules = lab.rules.value.map(NetworkRule::of),
        held = lab.paused.value.map { HeldRequest(it.id, it.method, it.url, it.time) },
        handled = lab.handled.value.takeLast(HANDLED_SENT).map { HandledRequest(it.time, it.method, it.url, it.outcome, it.millis) },
    )

    private companion object {
        const val HANDLED_SENT = 20
    }
}
