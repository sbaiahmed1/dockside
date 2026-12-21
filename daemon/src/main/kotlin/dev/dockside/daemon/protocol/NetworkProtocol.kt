package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import dev.dockside.network.NetworkLabService
import dev.dockside.network.NetworkRequest
import dev.dockside.network.RequestReplay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** A request as the list shows it. Times are seconds on the app's clock (start, response, end). */
@Serializable
data class RequestSummary(
    val id: String,
    val url: String,
    val name: String,
    val method: String,
    val status: Int? = null,
    val statusText: String = "",
    val type: String,
    val mimeType: String,
    val size: Long,
    val startTime: Double,
    val responseTime: Double? = null,
    val endTime: Double? = null,
    val durationMillis: Long? = null,
    val error: String? = null,
    val isWebSocket: Boolean,
    val finished: Boolean,
    /** Wall-clock start, in ms since the epoch. */
    val wallTimeMillis: Long,
    /** The GraphQL operations it carries, one per element of a batch. */
    val graphql: List<GraphQlOperationInfo> = emptyList(),
    /** The errors its GraphQL response carried, though its status was a success. */
    val graphqlErrors: String? = null,
) {
    companion object {
        fun of(r: NetworkRequest) = RequestSummary(
            r.id, r.url, r.name, r.method, r.status, r.statusText, r.type, r.mimeType, r.size, r.startTime, r.responseTime,
            r.endTime, r.durationMillis, r.error, r.isWebSocket, r.finished, r.wallTimeMillis,
            r.graphql.map { GraphQlOperationInfo(it.label, it.name, it.variables) }, r.graphqlErrors,
        )
    }
}

/** A GraphQL operation: [label] such as `query GetUser`, [variables] as JSON. */
@Serializable
data class GraphQlOperationInfo(val label: String, val name: String? = null, val variables: String? = null)

@Serializable
data class WsMessage(val sent: Boolean, val data: String, val time: Double)

/** A frame of the JavaScript stack that made a request: [line] 1-based, [column] 0-based; [inProject] when [file] is the project's own source. */
@Serializable
data class InitiatorFrame(val functionName: String, val file: String, val line: Int, val column: Int, val inProject: Boolean)

/** Headers keep their order and case; [requestBody] as sent; [messages] for a WebSocket. */
@Serializable
data class RequestDetails(
    val request: RequestSummary,
    val requestHeaders: List<List<String>>,
    val responseHeaders: List<List<String>>,
    val requestBody: String? = null,
    val messages: List<WsMessage> = emptyList(),
    /** Its body (or a WebSocket's older messages) was let go to stay within the memory budget. */
    val bodyDropped: Boolean = false,
    /** The JavaScript stack that made it, innermost first; empty when the app did not say. */
    val initiator: List<InitiatorFrame> = emptyList(),
)

@Serializable
data class RequestList(val requests: List<RequestSummary>, val source: String)

@Serializable
data class RequestId(val id: String)

@Serializable
data class ResponseBody(val body: String? = null, val base64: Boolean = false, val dropped: Boolean = false)

@Serializable
enum class NetworkProfile(val core: NetworkLabService.Profile) {
    @SerialName("none") NONE(NetworkLabService.Profile.NONE),
    @SerialName("fast4g") FAST_4G(NetworkLabService.Profile.FAST_4G),
    @SerialName("4g") G4(NetworkLabService.Profile.G4),
    @SerialName("3g") G3(NetworkLabService.Profile.G3),
    @SerialName("slow3g") SLOW_3G(NetworkLabService.Profile.SLOW_3G),
    @SerialName("edge") EDGE(NetworkLabService.Profile.EDGE),
    @SerialName("offline") OFFLINE(NetworkLabService.Profile.OFFLINE),
    ;

    companion object {
        fun of(p: NetworkLabService.Profile) = entries.first { it.core == p }
    }
}

@Serializable
enum class RuleAction { @SerialName("mock") MOCK, @SerialName("fail") FAIL, @SerialName("pause") PAUSE }

/** What to do with requests whose URL contains [url] (and use [method], when set). */
@Serializable
data class NetworkRule(
    val url: String,
    val method: String? = null,
    val action: RuleAction = RuleAction.MOCK,
    val status: Int = 200,
    val body: String = "",
    val contentType: String = "application/json",
    val delayMs: Int = 0,
) {
    fun toCore() = NetworkLabService.Rule(url, method?.ifBlank { null }, NetworkLabService.Rule.Action.valueOf(action.name), status, body, contentType, delayMs)

    companion object {
        fun of(r: NetworkLabService.Rule) = NetworkRule(r.url, r.method, RuleAction.valueOf(r.action.name), r.status, r.body, r.contentType, r.delayMs)
    }
}

@Serializable
data class HeldRequest(val id: Int, val method: String, val url: String, val time: Long)

/** What the proxy did with a request: "passed", "mocked 200", "failed by rule", "lost"… */
@Serializable
data class HandledRequest(val time: Long, val method: String, val url: String, val outcome: String, val millis: Long)

/** Throttling, loss, rules and held requests. [profileLabel] is the profile's name as shown ("Slow 3G"). */
@Serializable
data class NetworkLab(
    val profile: NetworkProfile,
    val profileLabel: String,
    val loss: Int,
    val rules: List<NetworkRule>,
    val held: List<HeldRequest>,
    /** The last requests the proxy handled, newest last. */
    val handled: List<HandledRequest> = emptyList(),
)

@Serializable
data class SetProfile(val profile: NetworkProfile)

@Serializable
data class SetLoss(val percent: Int)

@Serializable
data class SetRules(val rules: List<NetworkRule>)

@Serializable
data class Release(val id: Int, val proceed: Boolean)

/** A request to send or copy: headers as `[name, value]` pairs. */
@Serializable
data class RequestDraft(val method: String, val url: String, val headers: List<List<String>>, val body: String? = null) {
    fun toCore() = RequestReplay.Draft(method, url, headers.filter { it.size == 2 }.map { it[0] to it[1] }, body)

    companion object {
        fun of(d: RequestReplay.Draft) = RequestDraft(d.method, d.url, d.headers.map { listOf(it.first, it.second) }, d.body)
    }
}

@Serializable
data class DraftOf(val draft: RequestDraft)

@Serializable
data class CurlCommand(val command: String)

/** Why the request was not sent, or null when it was. */
@Serializable
data class ResendResult(val error: String? = null)

object NetworkProtocol {
    val list = Method("network.list", EMPTY, RequestList.serializer())
    val details = Method("network.details", RequestId.serializer(), RequestDetails.serializer())
    /** The response body; fetched from the app for DevTools-protocol requests. */
    val body = Method("network.body", RequestId.serializer(), ResponseBody.serializer())
    val clear = Method("network.clear", EMPTY, EMPTY)
    val getLab = Method("network.getLab", EMPTY, NetworkLab.serializer())
    val setProfile = Method("network.setProfile", SetProfile.serializer(), EMPTY)
    val setLoss = Method("network.setLoss", SetLoss.serializer(), EMPTY)
    val setRules = Method("network.setRules", SetRules.serializer(), EMPTY)
    /** Lets a request held at a breakpoint go on ([Release.proceed]) or fail. */
    val release = Method("network.release", Release.serializer(), EMPTY)
    /** A captured request as a draft to edit. */
    val draft = Method("network.draft", RequestId.serializer(), DraftOf.serializer())
    val curl = Method("network.curl", DraftOf.serializer(), CurlCommand.serializer())
    /** Sends the draft from the app (its own fetch), so it shows in the list like any request. */
    val resend = Method("network.resend", DraftOf.serializer(), ResendResult.serializer())

    /** Changed requests, in batches; only while subscribed. The same id may come again with newer values. */
    val requests = Event("network/requests", ListSerializer(RequestSummary.serializer()))
    val cleared = Event("network/cleared", EMPTY)
    val lab = Event("network/lab", NetworkLab.serializer())
}
