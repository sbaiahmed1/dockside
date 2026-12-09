package dev.dockside.cdp

import dev.dockside.core.host.docksideLogger

import dev.dockside.core.host.docksideLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class CdpEvent(val method: String, val params: JsonObject)

class CdpException(val code: Int, message: String) : RuntimeException(message)

/** A minimal Chrome DevTools Protocol client over a WebSocket. */
class CdpClient private constructor(private val url: String) {
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val _events = MutableSharedFlow<CdpEvent>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<CdpEvent> = _events.asSharedFlow()
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Raw incoming messages, for the proxy that forwards traffic to other debuggers. */
    var rawListener: ((String) -> Unit)? = null

    private lateinit var socket: WebSocket
    private val sendLock = Any()

    private suspend fun open() {
        val buffer = StringBuilder()
        val uri = URI(url)
        socket = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
            .newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            // React Native's inspector proxy only accepts a local Origin, and Expo CLI additionally
            // requires it to match the server's own host exactly: use the endpoint's host and port.
            .header("Origin", "http://${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}")
            .buildAsync(uri, object : WebSocket.Listener {
                override fun onOpen(webSocket: WebSocket) {
                    _connected.value = true
                    webSocket.request(1)
                }

                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    buffer.append(data)
                    if (last) {
                        val text = buffer.toString()
                        buffer.setLength(0)
                        // A large message (a heap snapshot chunk) leaves its capacity behind: let it go.
                        if (buffer.capacity() > 1024 * 1024) buffer.trimToSize()
                        dispatch(text)
                    }
                    webSocket.request(1)
                    return null
                }

                override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                    closed("closed ($statusCode $reason)")
                    return null
                }

                override fun onError(webSocket: WebSocket, error: Throwable) {
                    closed(error.message ?: "error")
                }
            }).await()
    }

    private fun dispatch(text: String) {
        // A listener that throws must not stop the reading: onText would never ask for the next message.
        rawListener?.let { listener -> runCatching { listener(text) }.onFailure { docksideLogger<CdpClient>().warn("The DevTools proxy failed on a message", it) } }
        val message = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val id = message["id"]?.jsonPrimitive?.content?.toIntOrNull()
        if (id != null) {
            val deferred = pending.remove(id) ?: return
            val error = message["error"]?.jsonObject
            if (error != null) {
                deferred.completeExceptionally(
                    CdpException(error["code"]?.jsonPrimitive?.int ?: -1, error["message"]?.jsonPrimitive?.content ?: "CDP error"),
                )
            } else {
                deferred.complete(message["result"]?.jsonObject ?: JsonObject(emptyMap()))
            }
        } else {
            val method = message["method"]?.jsonPrimitive?.content ?: return
            _events.tryEmit(CdpEvent(method, message["params"]?.jsonObject ?: JsonObject(emptyMap())))
        }
    }

    private fun closed(reason: String) {
        if (!_connected.value && pending.isEmpty()) return
        _connected.value = false
        docksideLog().info("CDP connection to $url $reason")
        pending.values.forEach { it.completeExceptionally(CdpException(-1, "Connection $reason")) }
        pending.clear()
    }

    suspend fun send(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutSeconds: Int = 15): JsonObject {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val text = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }.toString()
        sendRaw(text)
        return try {
            withTimeout(timeoutSeconds.seconds) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    /** Sends a pre-encoded message (used by the proxy, whose ids are remapped by the caller). */
    fun sendRaw(text: String) {
        synchronized(sendLock) {
            // Text frames must not interleave; the JDK client rejects concurrent sends.
            socket.sendText(text, true).join()
        }
    }

    fun allocateId(): Int = nextId.getAndIncrement()

    fun close() {
        runCatching { socket.sendClose(WebSocket.NORMAL_CLOSURE, "") }
        closed("closed by client")
    }

    companion object {
        val json = Json { ignoreUnknownKeys = true }

        suspend fun connect(url: String): CdpClient = CdpClient(url).also { it.open() }
    }
}

fun JsonElement?.str(): String? = runCatching { this?.jsonPrimitive?.content }.getOrNull()
