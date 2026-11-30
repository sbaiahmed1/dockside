package dev.dockside.network

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.dockside.cdp.CdpEvent
import dev.dockside.cdp.str
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** One HTTP request or WebSocket, assembled from DevTools Network events. */
class NetworkRequest(val id: String, val url: String, val method: String) {
    var type: String = ""
    var requestHeaders: Map<String, String> = emptyMap()
    var requestBody: String? = null
    var status: Int? = null
    var statusText: String = ""
    var responseHeaders: Map<String, String> = emptyMap()
    var mimeType: String = ""
    var responseBody: String? = null
    var responseBodyBase64 = false
    var size: Long = 0
    var error: String? = null
    var startTime: Double = 0.0
    var responseTime: Double? = null
    var endTime: Double? = null
    val wallTimeMillis: Long = System.currentTimeMillis()
    val frames = mutableListOf<WebSocketFrame>()
    /** Whether the body must be fetched with `Network.getResponseBody` (CDP source). */
    var bodyFromCdp = false

    val isWebSocket: Boolean get() = type == "WebSocket"
    val finished: Boolean get() = endTime != null || error != null
    val durationMillis: Long? get() = endTime?.let { ((it - startTime) * 1000).toLong() }
    val name: String get() = url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { url }
}

data class WebSocketFrame(val sent: Boolean, val data: String, val time: Double)

/** Collects the app's network traffic. */
@Service(Service.Level.PROJECT)
class NetworkService(private val project: Project, private val scope: CoroutineScope) {
    private val requests = ConcurrentHashMap<String, NetworkRequest>()
    private val order = mutableListOf<NetworkRequest>()

    private val _changes = MutableSharedFlow<NetworkRequest?>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Emits a changed request, or null when the list was cleared. */
    val changes: SharedFlow<NetworkRequest?> = _changes.asSharedFlow()

    @Volatile var source: String = "none"
        private set

    init {
        val bridge = RuntimeBridge.getInstance(project)
        bridge.onConnect { cdp ->
            // The injected runtime always intercepts fetch/XHR/WebSocket; the DevTools Network domain
            // (when the React Native build supports it) adds what JavaScript cannot see.
            runCatching { bridge.call("enableNetworkInterception") }
                .onFailure { thisLogger().info("Network interception unavailable", it) }
            val native = runCatching { cdp.send("Network.enable") }.isSuccess
            source = if (native) "JavaScript interception + DevTools protocol" else "JavaScript interception"
        }
        scope.launch {
            bridge.events.collect { event -> if (event.method.startsWith("Network.")) handle(event.method, event.params, fromCdp = true) }
        }
        scope.launch {
            bridge.messages.collect { message ->
                if (message.type != "network") return@collect
                val payload = message.payload as? JsonObject ?: return@collect
                handle(payload["method"].str() ?: return@collect, payload["params"] as? JsonObject ?: return@collect, fromCdp = false)
            }
        }
    }

    fun all(): List<NetworkRequest> = synchronized(order) { order.toList() }

    fun clear() {
        synchronized(order) { order.clear() }
        requests.clear()
        _changes.tryEmit(null)
    }

    private fun handle(method: String, params: JsonObject, fromCdp: Boolean) {
        val id = params["requestId"].str() ?: return
        when (method) {
            "Network.requestWillBeSent" -> {
                val request = params["request"]?.jsonObject ?: return
                // JavaScript requests already come from the runtime's interception; later events for
                // ids that were never recorded are ignored by update().
                if (fromCdp && params["type"].str() in JS_REQUEST_TYPES) return
                val entry = NetworkRequest(id, request["url"].str().orEmpty(), request["method"].str() ?: "GET").apply {
                    type = params["type"].str() ?: "Other"
                    requestHeaders = headers(request["headers"])
                    requestBody = request["postData"].str()
                    startTime = params["timestamp"].double() ?: 0.0
                    bodyFromCdp = fromCdp
                }
                // A redirect reuses the id: keep the latest hop.
                requests[id] = entry
                synchronized(order) {
                    order.removeAll { it.id == id }
                    order += entry
                    if (order.size > MAX_REQUESTS) order.removeAt(0).also { requests.remove(it.id) }
                }
                _changes.tryEmit(entry)
            }
            "Network.responseReceived" -> update(id) {
                val response = params["response"]?.jsonObject ?: return@update
                status = response["status"]?.jsonPrimitive?.intOrNull
                statusText = response["statusText"].str().orEmpty()
                responseHeaders = headers(response["headers"])
                mimeType = response["mimeType"].str().orEmpty()
                responseTime = params["timestamp"].double()
                params["type"].str()?.let { type = it }
            }
            "Network.dataReceived" -> update(id) { size += params["dataLength"]?.jsonPrimitive?.longOrNull ?: 0 }
            "Network.loadingFinished" -> update(id) {
                endTime = params["timestamp"].double() ?: responseTime ?: startTime
                params["encodedDataLength"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 }?.let { size = it }
                params["body"].str()?.let { responseBody = it }
            }
            "Network.loadingFailed" -> update(id) {
                error = if (params["canceled"]?.jsonPrimitive?.boolean == true) "Canceled" else params["errorText"].str() ?: "Failed"
                endTime = params["timestamp"].double() ?: startTime
            }
            "Network.webSocketCreated" -> {
                if (fromCdp) return
                val entry = NetworkRequest(id, params["url"].str().orEmpty(), "GET").apply {
                    type = "WebSocket"
                    startTime = System.currentTimeMillis() / 1000.0
                }
                requests[id] = entry
                synchronized(order) { order += entry }
                _changes.tryEmit(entry)
            }
            "Network.webSocketHandshakeResponseReceived" -> update(id) {
                status = params["response"]?.jsonObject?.get("status")?.jsonPrimitive?.intOrNull
            }
            "Network.webSocketFrameSent", "Network.webSocketFrameReceived" -> update(id) {
                val data = params["response"]?.jsonObject?.get("payloadData").str().orEmpty()
                synchronized(frames) { frames += WebSocketFrame(method.endsWith("Sent"), data, params["timestamp"].double() ?: 0.0) }
                size += data.length
            }
            "Network.webSocketClosed" -> update(id) { endTime = params["timestamp"].double() ?: (System.currentTimeMillis() / 1000.0) }
        }
    }

    private inline fun update(id: String, block: NetworkRequest.() -> Unit) {
        val entry = requests[id] ?: return
        entry.block()
        _changes.tryEmit(entry)
    }

    /** Loads the response body (lazily, for DevTools-protocol requests). */
    suspend fun loadBody(request: NetworkRequest): String? {
        request.responseBody?.let { return it }
        if (!request.bodyFromCdp || !request.finished) return null
        val cdp = RuntimeBridge.getInstance(project).client ?: return null
        val result = runCatching { cdp.send("Network.getResponseBody", buildJsonObject { put("requestId", request.id) }) }.getOrNull() ?: return null
        request.responseBodyBase64 = result["base64Encoded"]?.jsonPrimitive?.boolean == true
        request.responseBody = result["body"].str()
        return request.responseBody
    }

    private fun headers(element: kotlinx.serialization.json.JsonElement?): Map<String, String> =
        (element as? JsonObject)?.mapValues { (_, v) -> (v as? JsonPrimitive)?.content ?: v.toString() } ?: emptyMap()

    private fun kotlinx.serialization.json.JsonElement?.double(): Double? = (this as? JsonPrimitive)?.doubleOrNull

    companion object {
        const val MAX_REQUESTS = 2000
        private val JS_REQUEST_TYPES = setOf("XHR", "Fetch", "WebSocket")
        fun getInstance(project: Project): NetworkService = project.service()
    }
}
