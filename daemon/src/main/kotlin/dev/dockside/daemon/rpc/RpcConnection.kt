package dev.dockside.daemon.rpc

import dev.dockside.core.host.docksideLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext

/**
 * One JSON-RPC 2.0 peer over a framed stream: answers the requests it has handlers for, each in its own
 * coroutine of [scope] (so `$/cancelRequest` cancels it), and sends requests and notifications of its own.
 */
class RpcConnection(
    private val reader: MessageReader,
    private val writer: MessageWriter,
    private val scope: CoroutineScope,
) {
    private val log = docksideLogger<RpcConnection>()
    private val handlers = ConcurrentHashMap<String, suspend (JsonElement?) -> JsonElement>()
    private val notificationHandlers = ConcurrentHashMap<String, (JsonElement?) -> Unit>()
    private val running = ConcurrentHashMap<JsonElement, Job>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()
    private val nextId = AtomicLong()

    @Volatile
    var closed = false
        private set

    /** The methods this side answers. */
    val handledMethods: Set<String> get() = handlers.keys.toSet()

    fun handleRaw(method: String, handler: suspend (JsonElement?) -> JsonElement) {
        handlers[method] = handler
    }

    /**
     * Answers [method] with [handler]; [after] runs once the answer is written (to send events that must follow it).
     * Requests that arrive after one with an [after] wait until it has run: a client answers `daemon.hello` with
     * requests at once, and they must find the events it starts already started. Requests [inOrder] start in the order they
     * came, for what the user types or touches: up to where a handler first waits, none passes another.
     */
    fun <P, R> handle(method: Method<P, R>, inOrder: Boolean = false, after: ((R) -> Unit)? = null, handler: suspend (P) -> R) {
        handleRaw(method.name) { params -> decodeAndRun(method, params, handler) }
        if (inOrder) ordered += method.name
        if (after != null) afterReply[method.name] = { result -> after(protocolJson.decodeFromJsonElement(method.result, result)) }
    }

    private val ordered = ConcurrentHashMap.newKeySet<String>()
    private val oneByOne = Dispatchers.IO.limitedParallelism(1)
    private val afterReply = ConcurrentHashMap<String, (JsonElement) -> Unit>()

    /** Done once the last ordered request's handler starts; set by the reading thread only. */
    private var lastTurn: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Done once the last request with an `after` has answered and run it; set by the reading thread only. */
    private var afterDone: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private suspend fun <P, R> decodeAndRun(method: Method<P, R>, params: JsonElement?, handler: suspend (P) -> R): JsonElement {
        val decoded = try {
            protocolJson.decodeFromJsonElement(method.params, params ?: JsonObject(emptyMap()))
        } catch (e: SerializationException) {
            throw RpcException(RpcErrors.INVALID_PARAMS, "Invalid parameters for ${method.name}: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw RpcException(RpcErrors.INVALID_PARAMS, "Invalid parameters for ${method.name}: ${e.message}")
        }
        return protocolJson.encodeToJsonElement(method.result, handler(decoded))
    }

    fun onNotification(method: String, handler: (JsonElement?) -> Unit) {
        notificationHandlers[method] = handler
    }

    fun <T> notify(event: Event<T>, payload: T) = notifyRaw(event.name, protocolJson.encodeToJsonElement(event.payload, payload))

    fun notifyRaw(method: String, params: JsonElement) {
        if (closed) return
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        })
    }

    /** Sends a request to the other side and waits for its answer (an [RpcException] for an error answer). */
    suspend fun <P, R> request(method: Method<P, R>, params: P): R {
        val result = requestRaw(method.name, protocolJson.encodeToJsonElement(method.params, params))
        return protocolJson.decodeFromJsonElement(method.result, result)
    }

    suspend fun requestRaw(method: String, params: JsonElement): JsonElement {
        if (closed) throw IOException("connection closed")
        // String ids, so they never collide with the client's numeric ones in logs.
        val id = "d${nextId.incrementAndGet()}"
        val answer = CompletableDeferred<JsonElement>()
        pending[id] = answer
        try {
            send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            })
            return answer.await()
        } catch (e: CancellationException) {
            if (!closed) notifyRaw("\$/cancelRequest", buildJsonObject { put("id", id) })
            throw e
        } finally {
            pending.remove(id)
        }
    }

    /** Reads and dispatches messages until the stream ends; then fails the requests still waiting. */
    fun run() {
        try {
            while (true) {
                val text = try {
                    reader.read() ?: break
                } catch (e: FramingException) {
                    // The stream can't be trusted past a broken frame.
                    log.warn("Protocol stream broken: ${e.message}")
                    sendError(JsonNull, RpcErrors.PARSE_ERROR, e.message ?: "bad frame")
                    break
                }
                dispatch(text)
            }
        } catch (e: IOException) {
            log.info("Protocol stream ended: ${e.message}")
        } finally {
            closed = true
            pending.values.forEach { it.completeExceptionally(IOException("connection closed")) }
            running.values.forEach { it.cancel() }
        }
    }

    private fun dispatch(text: String) {
        val message = try {
            protocolJson.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: run {
            sendError(JsonNull, RpcErrors.PARSE_ERROR, "Not a JSON object")
            return
        }
        val id = message["id"]?.takeIf { it !is JsonNull }
        val method = (message["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when {
            method != null && id != null -> answer(id, method, message["params"])
            method != null -> notification(method, message["params"])
            id != null && ("result" in message || "error" in message) -> response(id, message)
            else -> sendError(id ?: JsonNull, RpcErrors.INVALID_REQUEST, "Neither a request, a notification nor a response")
        }
    }

    private fun answer(id: JsonElement, method: String, params: JsonElement?) {
        val handler = handlers[method] ?: run {
            sendError(id, RpcErrors.METHOD_NOT_FOUND, "Unknown method $method")
            return
        }
        val previous = afterDone
        val done = if (afterReply.containsKey(method)) kotlinx.coroutines.CompletableDeferred<Unit>().also { afterDone = it } else null
        val turn = lastTurn.takeIf { method in ordered }
        val started = if (method in ordered) kotlinx.coroutines.CompletableDeferred<Unit>().also { lastTurn = it } else null
        val job = scope.launch(if (method in ordered) oneByOne else EmptyCoroutineContext, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                previous?.await()
                turn?.await()
                // The next one is resumed on the same single thread: once this handler first waits, or is done.
                started?.complete(Unit)
                val result = handler(params)
                send(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", result)
                })
                afterReply[method]?.let { then -> runCatching { then(result) }.onFailure { log.warn("After $method failed", it) } }
            } catch (e: RpcException) {
                sendError(id, e.code, e.message ?: "", e.data)
            } catch (e: CancellationException) {
                sendError(id, RpcErrors.REQUEST_CANCELLED, "Cancelled")
            } catch (e: Exception) {
                log.warn("$method failed", e)
                sendError(id, RpcErrors.INTERNAL_ERROR, e.message ?: e.toString())
            }
        }
        // Also when it was cancelled before it ran. The next one still waits for those before this one.
        job.invokeOnCompletion {
            done?.complete(Unit)
            if (turn == null) started?.complete(Unit) else turn.invokeOnCompletion { started?.complete(Unit) }
            running.remove(id)
        }
        running[id] = job
        job.start()
    }

    private fun notification(method: String, params: JsonElement?) {
        if (method == "\$/cancelRequest") {
            val id = (params as? JsonObject)?.get("id") ?: return
            running[id]?.cancel()
            return
        }
        val handler = notificationHandlers[method]
        if (handler == null) {
            // Unknown notifications are dropped, as JSON-RPC asks; `$/` ones are optional by convention.
            if (!method.startsWith("\$/")) log.debug("Unknown notification $method")
            return
        }
        try {
            handler(params)
        } catch (e: Exception) {
            log.warn("Notification $method failed", e)
        }
    }

    private fun response(id: JsonElement, message: JsonObject) {
        val waiting = pending[(id as? JsonPrimitive)?.contentOrNull ?: return] ?: return
        val error = message["error"] as? JsonObject
        if (error != null) {
            waiting.completeExceptionally(RpcException(
                error["code"]?.jsonPrimitive?.intOrNull ?: RpcErrors.INTERNAL_ERROR,
                (error["message"] as? JsonPrimitive)?.contentOrNull ?: "error",
                error["data"],
            ))
        } else {
            waiting.complete(message["result"] ?: JsonNull)
        }
    }

    private fun sendError(id: JsonElement, code: Int, text: String, data: JsonElement? = null) = send(buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", text)
            if (data != null) put("data", data)
        })
    })

    private fun send(message: JsonObject) {
        try {
            writer.write(message.toString())
        } catch (e: IOException) {
            closed = true
            log.info("Could not write to the protocol stream: ${e.message}")
        }
    }
}
