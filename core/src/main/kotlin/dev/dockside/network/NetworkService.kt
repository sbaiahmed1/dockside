package dev.dockside.network

import dev.dockside.cdp.CdpEvent
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.Symbolicator
import dev.dockside.cdp.str
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.secrets.Secrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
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
    /** Whether its body (or a WebSocket's older messages) was let go to stay within the memory budget. */
    @Volatile var bodyDropped = false
    /** The JavaScript stack that made it, innermost first: bundle locations, then source files once Metro mapped them. */
    @Volatile var initiator: List<StackFrame> = emptyList()

    /** Where in the project's code it was made: the innermost frame of the project's own source, if any. */
    val initiatorInProject: StackFrame? get() = initiator.firstOrNull { it.isProjectSource }

    /** Characters of body and messages kept for it (what the memory budget counts). */
    internal fun keptChars(): Long =
        (requestBody?.length ?: 0).toLong() + (responseBody?.length ?: 0) + synchronized(frames) { frames.sumOf { it.data.length.toLong() } }

    val isWebSocket: Boolean get() = type == "WebSocket"
    val finished: Boolean get() = endTime != null || error != null
    val durationMillis: Long? get() = endTime?.let { ((it - startTime) * 1000).toLong() }
    val name: String get() = graphql.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.name ?: "(anonymous ${it.type ?: "query"})" }
        ?: url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { url }

    /** The GraphQL operations it carries (more than one in a batch), read once from its URL and body. */
    val graphql: List<GraphQlOperation> get() {
        graphqlKept?.let { return it }
        val key = url to requestBody
        graphqlCache?.takeIf { it.first == key }?.let { return it.second }
        return GraphQl.operations(url, requestBody).also { graphqlCache = key to it }
    }
    @Volatile private var graphqlCache: Pair<Pair<String, String?>, List<GraphQlOperation>>? = null

    /** The operations as they were when the body was let go; long variables go with the body. */
    @Volatile private var graphqlKept: List<GraphQlOperation>? = null

    /** Lets go of its bodies and messages, for the memory budget; it stays listed, under the same name. */
    internal fun dropBody() {
        graphqlKept = graphql.map { op -> op.copy(variables = op.variables?.takeIf { it.length <= MAX_KEPT_VARIABLES }) }
        graphqlCache = null
        requestBody = null
        responseBody = null
        synchronized(frames) { frames.clear() }
        bodyDropped = true
    }

    /** The `errors` its GraphQL response carried, whatever its HTTP status. */
    @Volatile var graphqlErrors: String? = null

    /** It failed: an error, an HTTP error status, or GraphQL errors. */
    val failed: Boolean get() = error != null || (status ?: 0) >= 400 || graphqlErrors != null

    private companion object {
        const val MAX_KEPT_VARIABLES = 1000
    }
}

/**
 * [NetworkRequest.initiator] as text, one frame a line: the project's own frames when there are some (where a
 * developer would look), else the first few as they are. Paths under [root] are shown relative to it.
 */
fun NetworkRequest.initiatorText(root: java.io.File? = null, max: Int = 8): String? {
    if (initiator.isEmpty()) return null
    fun place(f: StackFrame): String {
        val path = root?.let { r -> f.file.removePrefix(r.path.trimEnd('/') + "/").takeIf { it != f.file } } ?: f.file
        return "$path:${f.line}:${f.column}"
    }
    val ours = initiator.filter { it.isProjectSource }
    val shown = ours.ifEmpty { initiator }.take(max)
    return buildString {
        shown.forEach { append("  at ${it.functionName.ifEmpty { "<anonymous>" }} (${place(it)})\n") }
        if (ours.isEmpty()) append("  (no frame in the project's source: not mapped yet, or made by a library)\n")
    }.trimEnd()
}

/** Where [NetworkRequest.initiatorInProject] is, short: `src/api.ts:12`. */
fun NetworkRequest.initiatorShort(root: java.io.File? = null): String? = initiatorInProject?.let { f ->
    val path = root?.let { r -> f.file.removePrefix(r.path.trimEnd('/') + "/").takeIf { it != f.file } } ?: f.file.substringAfterLast('/')
    "$path:${f.line}"
}

data class WebSocketFrame(val sent: Boolean, val data: String, val time: Double)

/** Collects the app's network traffic. */
class NetworkService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    private val requests = ConcurrentHashMap<String, NetworkRequest>()
    private val order = mutableListOf<NetworkRequest>()

    private val _changes = MutableSharedFlow<NetworkRequest?>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Emits a changed request, or null when the list was cleared. */
    val changes: SharedFlow<NetworkRequest?> = _changes.asSharedFlow()

    private var interceptSoon: Job? = null

    /**
     * Listed requests whose initiator is to be mapped, by id (guarded by [order]): a request that leaves the list
     * leaves here too, and a redirect takes its first hop's place. They are mapped one after the other: in a burst
     * from one place in the code, the first answer fills the symbolicator's cache and the others need no request to Metro.
     */
    private val toMap = LinkedHashMap<String, NetworkRequest>()
    private val mapSoon = Channel<Unit>(Channel.CONFLATED)

    private fun nextToMap(): NetworkRequest? = synchronized(order) { toMap.keys.firstOrNull()?.let(toMap::remove) }

    /** Metro's symbolicator while the app is connected; replaced in tests. */
    internal var symbolicator: () -> Symbolicator? = { RuntimeBridge.getInstance(ctx).symbolicator }

    @Volatile var source: String = "none"
        private set

    init {
        val bridge = RuntimeBridge.getInstance(ctx)
        bridge.onConnect { cdp ->
            // The injected runtime always intercepts fetch/XHR/WebSocket; the DevTools Network domain
            // (when the React Native build supports it) adds what JavaScript cannot see.
            runCatching { bridge.call("enableNetworkInterception") }
                .onFailure { docksideLog().info("Network interception unavailable", it) }
            val native = runCatching { cdp.send("Network.enable") }.isSuccess
            source = if (native) "JavaScript interception + DevTools protocol" else "JavaScript interception"
        }
        scope.launch {
            for (signal in mapSoon) while (true) {
                val entry = nextToMap() ?: break
                try {
                    mapInitiator(entry)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    docksideLog().info("Could not map a request's call stack", e)
                }
            }
        }
        scope.launch {
            // The secrets are read before the first event, so that a value changed later is still hidden in what is recorded here.
            bridge.events.onSubscription { runCatching { Secrets.of(ctx) } }.collect { event -> if (event.method.startsWith("Network.")) handle(event.method, event.params, fromCdp = true) }
        }
        scope.launch {
            bridge.messages.collect { message ->
                // A reload can keep the debugger connection and only replace the JS context: the runtime
                // injected into the new one says "ready", often before the bundle has set up XMLHttpRequest,
                // so it intercepts once that is there.
                if (message.type == "ready") {
                    interceptSoon?.cancel()
                    interceptSoon = launch {
                        repeat(INTERCEPT_TRIES) {
                            val done = runCatching { bridge.call("enableNetworkInterception") }.getOrNull()
                            if ((done as? JsonPrimitive)?.booleanOrNull == true) return@launch
                            delay(INTERCEPT_EVERY_MS)
                        }
                    }
                    return@collect
                }
                if (message.type != "network") return@collect
                val payload = message.payload as? JsonObject ?: return@collect
                handle(payload["method"].str() ?: return@collect, payload["params"] as? JsonObject ?: return@collect, fromCdp = false)
            }
        }
    }

    fun all(): List<NetworkRequest> = synchronized(order) { order.toList() }

    fun clear() {
        synchronized(order) {
            order.clear()
            requests.clear()
            toMap.clear()
            keptChars.set(0)
            _changes.tryEmit(null)
        }
    }

    /** An event as the app's runtime reports it, for tests outside `core`. */
    fun receiveForTest(method: String, params: JsonObject) = handle(method, params, fromCdp = false)

    internal fun handle(method: String, params: JsonObject, fromCdp: Boolean) {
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
                    initiator = Symbolicator.fromCdp((params["initiator"] as? JsonObject)?.get("stack") as? JsonObject)
                }
                // A redirect reuses the id: keep the latest hop.
                add(entry, replacing = true)
                keep(entry.requestBody?.length ?: 0)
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
                params["body"].str()?.let {
                    responseBody = it
                    keep(it.length)
                    if (graphql.isNotEmpty()) graphqlErrors = GraphQl.errors(it)
                }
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
                add(entry, replacing = false)
            }
            "Network.webSocketHandshakeResponseReceived" -> update(id) {
                status = params["response"]?.jsonObject?.get("status")?.jsonPrimitive?.intOrNull
            }
            "Network.webSocketFrameSent", "Network.webSocketFrameReceived" -> update(id) {
                val full = params["response"]?.jsonObject?.get("payloadData").str().orEmpty()
                val data = if (full.length > MAX_FRAME_CHARS) full.take(MAX_FRAME_CHARS) + "… (${full.length - MAX_FRAME_CHARS} more characters)" else full
                var freed = 0L
                synchronized(frames) {
                    frames += WebSocketFrame(method.endsWith("Sent"), data, params["timestamp"].double() ?: 0.0)
                    while (frames.size > MAX_FRAMES_PER_SOCKET) {
                        freed += frames.removeAt(0).data.length
                        bodyDropped = true
                    }
                }
                size += full.length
                keep(data.length - freed)
            }
            "Network.webSocketClosed" -> update(id) { endTime = params["timestamp"].double() ?: (System.currentTimeMillis() / 1000.0) }
        }
    }

    /** Maps [entry]'s initiator to source files through Metro, then shows it again if it is still listed. */
    private suspend fun mapInitiator(entry: NetworkRequest) {
        val mapped = symbolicator()?.symbolicate(entry.initiator) ?: return
        if (mapped == entry.initiator) return
        // Cleared, or replaced by a redirect, while Metro answered: showing it again would bring it back.
        synchronized(order) {
            if (requests[entry.id] !== entry) return
            entry.initiator = mapped
            _changes.tryEmit(entry)
        }
    }

    private inline fun update(id: String, block: NetworkRequest.() -> Unit) {
        val entry = requests[id] ?: return
        entry.block()
        _changes.tryEmit(entry)
    }

    /** Characters of bodies and messages kept (see [MAX_BODY_CHARS]). */
    private val keptChars = java.util.concurrent.atomic.AtomicLong()

    /** Characters of bodies and messages kept now (for tests). */
    internal val kept: Long get() = keptChars.get()

    /** Adds a request (or WebSocket) to the list, the oldest going past [MAX_REQUESTS]. */
    private fun add(entry: NetworkRequest, replacing: Boolean) {
        synchronized(order) {
            requests[entry.id] = entry
            if (entry.initiator.isEmpty()) toMap.remove(entry.id) else toMap[entry.id] = entry
            if (replacing) order.removeAll { (it.id == entry.id).also { same -> if (same) keptChars.addAndGet(-it.keptChars()) } }
            order += entry
            while (order.size > MAX_REQUESTS) order.removeAt(0).also {
                requests.remove(it.id)
                toMap.remove(it.id)
                keptChars.addAndGet(-it.keptChars())
            }
        }
        _changes.tryEmit(entry)
        mapSoon.trySend(Unit)
    }

    /**
     * Counts [chars] more kept, and past the budget lets go of the oldest bodies and messages
     * (the requests stay listed, saying so): a few large responses or a chatty WebSocket must not
     * hold hundreds of megabytes.
     */
    private fun keep(chars: Long) {
        if (keptChars.addAndGet(chars) <= MAX_BODY_CHARS) return
        synchronized(order) {
            for (old in order) {
                if (keptChars.get() <= MAX_BODY_CHARS * 3 / 4) break
                val before = old.keptChars()
                if (before == 0L) continue
                old.dropBody()
                keptChars.addAndGet(-before)
            }
        }
    }

    private fun keep(chars: Int) = keep(chars.toLong())

    /** Lets go of every kept body and WebSocket message (memory running low); the requests stay listed. */
    fun dropBodies() {
        synchronized(order) {
            for (r in order) {
                if (r.keptChars() == 0L) continue
                r.dropBody()
            }
        }
        keptChars.set(0)
    }

    /** Loads the response body (lazily, for DevTools-protocol requests). */
    suspend fun loadBody(request: NetworkRequest): String? {
        request.responseBody?.let { return it }
        if (request.bodyDropped && !request.bodyFromCdp) return null
        if (!request.bodyFromCdp || !request.finished) return null
        val cdp = RuntimeBridge.getInstance(ctx).client ?: return null
        val result = runCatching { cdp.send("Network.getResponseBody", buildJsonObject { put("requestId", request.id) }) }.getOrNull() ?: return null
        request.responseBodyBase64 = result["base64Encoded"]?.jsonPrimitive?.boolean == true
        val body = result["body"].str()
        // A large body is shown, not kept: fetched again when it is looked at again.
        if (body != null && body.length <= MAX_KEPT_FETCHED_CHARS) {
            request.responseBody = body
            keep(body.length)
        }
        return body
    }

    private fun headers(element: kotlinx.serialization.json.JsonElement?): Map<String, String> =
        (element as? JsonObject)?.mapValues { (_, v) -> (v as? JsonPrimitive)?.content ?: v.toString() } ?: emptyMap()

    private fun kotlinx.serialization.json.JsonElement?.double(): Double? = (this as? JsonPrimitive)?.doubleOrNull

    companion object : ServiceKey<NetworkService>(::NetworkService) {
        const val MAX_REQUESTS = 1000
        /** Tries to intercept in a new JS context: often, so few of the app's first requests go unseen, for 15 s. */
        private const val INTERCEPT_EVERY_MS = 50L
        private const val INTERCEPT_TRIES = 300
        /** Bodies and WebSocket messages kept, in characters (about twice as many bytes). */
        const val MAX_BODY_CHARS = 32L * 1024 * 1024
        /** A body fetched over the DevTools protocol larger than this is shown but not kept. */
        const val MAX_KEPT_FETCHED_CHARS = 1024 * 1024
        const val MAX_FRAMES_PER_SOCKET = 1000
        const val MAX_FRAME_CHARS = 64 * 1024
        private val JS_REQUEST_TYPES = setOf("XHR", "Fetch", "WebSocket")
    }
}
