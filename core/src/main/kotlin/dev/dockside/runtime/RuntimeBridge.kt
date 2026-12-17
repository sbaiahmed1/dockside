package dev.dockside.runtime

import dev.dockside.cdp.CdpClient
import dev.dockside.cdp.CdpEvent
import dev.dockside.cdp.InspectorTarget
import dev.dockside.cdp.InspectorTargets
import dev.dockside.cdp.Symbolicator
import dev.dockside.cdp.str
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DeviceManager
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import dev.dockside.project.MetroState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

sealed interface BridgeState {
    data object Disconnected : BridgeState
    data class Connected(val target: InspectorTarget, val port: Int) : BridgeState
}

/** A message the injected runtime sent with `send(type, payload)`. */
class RuntimeMessage(val type: String, val payload: JsonElement)

/**
 * Keeps a DevTools-protocol connection to the running app (through Metro's inspector proxy),
 * injects the Dockside runtime into every JS context and relays its messages. [RuntimeBridge] is the
 * app on the selected device; [MirrorBridge] the app on the mirrored one.
 */
open class AppBridge(private val ctx: DocksideContext, private val forMirror: Boolean) : AutoCloseable {
    private val scope: CoroutineScope get() = ctx.scope

    /** The device whose app this bridge talks to. */
    private fun device(): dev.dockside.device.DeviceDescriptor? {
        val devices = DeviceManager.getInstance(ctx)
        return if (forMirror) devices.mirror.value?.device else devices.selected.value
    }

    private val _state = MutableStateFlow<BridgeState>(BridgeState.Disconnected)
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    // Buffers hold whole events while a collector is busy: kept modest (each can be large).
    private val _events = MutableSharedFlow<CdpEvent>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Every CDP event from the app (console, exceptions, network...). */
    val events: SharedFlow<CdpEvent> = _events.asSharedFlow()

    private val _messages = MutableSharedFlow<RuntimeMessage>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<RuntimeMessage> = _messages.asSharedFlow()

    @Volatile var client: CdpClient? = null
        private set
    @Volatile var symbolicator: Symbolicator? = null
        private set

    private val runtimeSource: String by lazy {
        javaClass.getResource("/runtime/dockside-runtime.js")?.readText() ?: error("dockside-runtime.js is missing from the plugin")
    }

    /** Extra setup run on every new connection (e.g. enabling the Network domain). */
    private val connectHooks = mutableListOf<suspend (CdpClient) -> Unit>()

    fun onConnect(hook: suspend (CdpClient) -> Unit) {
        synchronized(connectHooks) { connectHooks += hook }
        client?.let { c -> scope.launch { runCatching { hook(c) } } }
    }

    init {
        // Switching devices reconnects to the app running on the newly selected device.
        scope.launch {
            var previous: String? = null
            val devices = DeviceManager.getInstance(ctx)
            val changes = if (forMirror) devices.mirror.map { it?.device } else devices.selected
            changes.collect { device ->
                val id = device?.id
                if (previous != null && id != previous) {
                    client?.close()
                    // The socket's port forward on the device no longer used (a mirror stopped, another device chosen).
                    removeReverses(id)
                }
                previous = id
            }
        }
        scope.launch {
            MetroService.getInstance(ctx).state.collectLatest { metro ->
                if (metro is MetroState.Running) maintain(metro.port) else disconnect()
            }
        }
    }

    private suspend fun maintain(port: Int) {
        symbolicator = Symbolicator(port)
        while (true) {
            try {
                val target = findTarget(port)
                if (target != null) {
                    connect(target, port)
                    // Wait until the connection drops (app reload with a new page, app closed...).
                    client?.connected?.first { !it }
                    disconnect()
                }
            } catch (e: CancellationException) {
                disconnect()
                throw e
            } catch (e: Exception) {
                docksideLog().info("Runtime connection failed", e)
                disconnect()
            }
            delay(1500)
        }
    }

    private suspend fun findTarget(port: Int): InspectorTarget? {
        val device = device()
        if (forMirror && device == null) return null
        val targets = runCatching { InspectorTargets.list(port) }.getOrDefault(emptyList())
        val identity = AppRunner.getInstance(ctx).identity
        if (device != null && dev.dockside.device.ios.Devicectl.isPhysical(device)) {
            val others = DeviceManager.getInstance(ctx).devices.value
                .any { it.id != device.id && it.running && dev.dockside.device.ios.Devicectl.isPhysical(it) }
            return InspectorTargets.chooseOnPhysicalIos(targets, identity?.idFor(device.platform), device.name, alone = !others)
        }
        val onDevice: ((InspectorTarget) -> Boolean)? = when (device?.platform) {
            null -> null
            dev.dockside.device.DevicePlatform.IOS -> { t -> InspectorTargets.runsOn(t, device.name, null) }
            dev.dockside.device.DevicePlatform.ANDROID -> {
                val model = androidModel(device) ?: return null
                val matcher: (InspectorTarget) -> Boolean = { t -> InspectorTargets.runsOn(t, null, model) }
                matcher
            }
        }
        return InspectorTargets.choose(targets, device?.let { identity?.idFor(it.platform) }, onDevice)
    }

    private val androidModels = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The device model Metro reports for an Android device (`ro.product.model`). */
    private suspend fun androidModel(device: dev.dockside.device.DeviceDescriptor): String? {
        androidModels[device.id]?.let { return it }
        val adb = DeviceManager.getInstance(ctx).android.adbFor(device) ?: return null
        val model = adb.shell("getprop", "ro.product.model").stdout.trim().takeIf { it.isNotEmpty() } ?: return null
        androidModels[device.id] = model
        return model
    }

    private suspend fun connect(target: InspectorTarget, port: Int) {
        val cdp = CdpClient.connect(target.webSocketUrl)
        client = cdp
        socketFailures.set(0)
        scope.launch(Dispatchers.Default) {
            cdp.events.collect { event ->
                when (event.method) {
                    "Runtime.bindingCalled" -> onBinding(event.params)
                    "Runtime.executionContextCreated" -> launch { inject(cdp) }
                }
                _events.emit(event)
            }
        }
        cdp.send("Runtime.enable")
        runCatching { cdp.send("Log.enable") }
        cdp.send("Runtime.addBinding", buildJsonObject { put("name", BINDING) })
        runCatching { cdp.send("Page.addScriptToEvaluateOnNewDocument", buildJsonObject { put("source", runtimeSource) }) }
        inject(cdp)
        _state.value = BridgeState.Connected(target, port)
        val hooks = synchronized(connectHooks) { connectHooks.toList() }
        hooks.forEach { hook -> runCatching { hook(cdp) }.onFailure { docksideLog().info("Connect hook failed", it) } }
    }

    private suspend fun inject(cdp: CdpClient) {
        runCatching {
            cdp.send("Runtime.evaluate", buildJsonObject {
                put("expression", runtimeSource)
                put("silent", true)
            })
        }.onFailure { docksideLog().info("Runtime injection failed", it) }
        openSocket(cdp)
    }

    /** The direct socket to the runtime, once it has connected (see [RuntimeSockets]). */
    @Volatile private var socket: RuntimeSockets.Connection? = null
    @Volatile private var socketKey: String? = null
    /** Sockets that opened but did not carry a call, for this CDP connection: after a few, CDP only. */
    private val socketFailures = java.util.concurrent.atomic.AtomicInteger()
    /** The `adb reverse` forwards made for the socket, by "device id:port", to undo when done with the device. */
    private val reversed = java.util.concurrent.ConcurrentHashMap<String, Pair<dev.dockside.device.android.Adb, Int>>()

    /** Undoes the socket's port forwards on every device but [keep] (the one still in use). */
    private fun removeReverses(keep: String?) {
        val gone = reversed.filterKeys { keep == null || !it.startsWith("$keep:") }
        gone.keys.forEach { reversed.remove(it) }
        if (gone.isNotEmpty()) scope.launch { gone.values.forEach { (adb, port) -> runCatching { adb.removeReverse(port) } } }
    }

    /** Whether calls and messages go over the direct socket rather than CDP (for tests). */
    val direct: Boolean get() = socket?.open == true

    /**
     * Asks the runtime to connect to the IDE's socket. Without it (a physical iPhone, which cannot
     * reach the Mac's loopback, or a runtime too old) everything still goes over CDP.
     */
    private val socketOpening = kotlinx.coroutines.sync.Mutex()

    /** One at a time: two at once (an injection and a new JS context) left the runtime on a key no longer expected. */
    private suspend fun openSocket(cdp: CdpClient) {
        val key = socketOpening.withLock { openSocketNow(cdp) } ?: return
        // Not working a few seconds later (refused, or never reached): once more, a few times at most.
        scope.launch {
            delay(5000)
            if (socketKey == key && socket == null && client === cdp && cdp.connected.value && socketFailures.incrementAndGet() < MAX_SOCKET_FAILURES) openSocket(cdp)
        }
    }

    private suspend fun openSocketNow(cdp: CdpClient): String? {
        val device = device()
        if (device != null && device.id.startsWith("device:")) return null
        val sockets = RuntimeSockets.getInstance()
        val port = sockets.port
        if (device?.platform == dev.dockside.device.DevicePlatform.ANDROID && !reversed.containsKey("${device.id}:$port")) {
            val adb = DeviceManager.getInstance(ctx).android.adbFor(device) ?: return null
            if (runCatching { adb.reverse(port) }.onFailure { docksideLog().info("Runtime socket: adb reverse failed", it) }.isFailure) return null
            reversed["${device.id}:$port"] = adb to port
        }
        val key = java.util.UUID.randomUUID().toString()
        socketKey?.let { sockets.forget(it) }
        socketKey = key
        sockets.expect(key, RuntimeSockets.Listener(
            onOpen = { connection ->
                docksideLog().info("Runtime socket ${if (forMirror) "mirror" else "main"} opened (current ${socketKey == key})")
                if (socketKey != key) connection.close()
                // Used only once a call has made the round trip over it.
                else scope.launch {
                    if (probe(connection) && socketKey == key) {
                        socketFailures.set(0)
                        socket = connection
                    } else {
                        socketFailures.incrementAndGet()
                        connection.close()
                    }
                }
            },
            onText = { text -> onRuntimeMessage(text) },
            onClose = {
                docksideLog().info("Runtime socket ${if (forMirror) "mirror" else "main"} closed (current ${socketKey == key}, cdp same ${client === cdp}, connected ${cdp.connected.value})")
                if (socketKey == key) {
                    socket = null
                    // Still connected over CDP (the app was not reloaded): connect again.
                    scope.launch {
                        delay(1000)
                        if (socketKey == key && client === cdp && cdp.connected.value && socketFailures.get() < MAX_SOCKET_FAILURES) openSocket(cdp)
                    }
                }
            },
        ))
        docksideLog().info("Runtime socket ${if (forMirror) "mirror" else "main"}: asking the runtime to connect to port $port")
        runCatching {
            cdp.send("Runtime.evaluate", buildJsonObject {
                put("expression", "globalThis.$GLOBAL && typeof globalThis.$GLOBAL.connect === 'function' && globalThis.$GLOBAL.connect(${JsonPrimitive("ws://127.0.0.1:$port/?key=$key")})")
                put("silent", true)
            })
        }
        return key
    }

    /** Whether a call over [connection] comes back (a socket can open and still not carry messages). */
    private suspend fun probe(connection: RuntimeSockets.Connection): Boolean {
        val id = nextCallId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement?>()
        pendingCalls[id] = deferred
        return try {
            connection.send(buildJsonObject { put("id", id); put("name", "ping"); put("args", JsonNull) }.toString())
            val answer = kotlinx.coroutines.withTimeoutOrNull(PROBE_TIMEOUT) { deferred.await() }
            docksideLog().info("Runtime socket ${if (forMirror) "mirror" else "main"}: ping ${if (answer != null) "answered" else "not answered, staying on CDP"}")
            answer != null
        } catch (e: Exception) {
            false
        } finally {
            pendingCalls.remove(id)
        }
    }

    private suspend fun onBinding(params: JsonObject) {
        if (params["name"].str() != BINDING) return
        val payload = params["payload"].str() ?: return
        onRuntimeMessage(payload)
    }

    private fun onRuntimeMessage(payload: String) {
        val message = runCatching { CdpClient.json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
        val type = message["type"].str() ?: return
        val body = message["payload"] ?: JsonNull
        when (type) {
            "result" -> completeCall(body)
            "socketEvent" -> docksideLog().info("Runtime socket ${if (forMirror) "mirror" else "main"} (runtime side): $body")
            else -> _messages.tryEmit(RuntimeMessage(type, body))
        }
    }

    /** Evaluates an expression in the app and returns its value (JSON), or null. */
    suspend fun evaluate(expression: String, awaitPromise: Boolean = false): JsonElement? {
        val cdp = client ?: return null
        val result = cdp.send("Runtime.evaluate", buildJsonObject {
            put("expression", expression)
            put("returnByValue", true)
            put("awaitPromise", awaitPromise)
            put("silent", true)
        })
        result["exceptionDetails"]?.let { details ->
            throw IllegalStateException(details.jsonObject["exception"]?.jsonObject?.get("description").str() ?: details.toString())
        }
        return result["result"]?.jsonObject?.get("value")
    }

    /** Calls a synchronous handler registered in the injected runtime. */
    suspend fun call(name: String, args: JsonElement = JsonNull): JsonElement? =
        evaluate("globalThis.$GLOBAL.call(${JsonPrimitive(name)}, $args)")

    private val nextCallId = java.util.concurrent.atomic.AtomicInteger(1)
    private val pendingCalls = java.util.concurrent.ConcurrentHashMap<Int, CompletableDeferred<JsonElement?>>()

    /**
     * Calls a handler that may return a promise. The result comes back as a `result` message:
     * CDP's awaitPromise cannot be used because React Native replaces the native Promise.
     */
    suspend fun callAsync(name: String, args: JsonElement = JsonNull, timeoutMillis: Long = 10_000): JsonElement? {
        if (client == null) return null
        val id = nextCallId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement?>()
        pendingCalls[id] = deferred
        try {
            val direct = socket
            if (direct != null && direct.open) {
                val sent = runCatching {
                    direct.send(buildJsonObject { put("id", id); put("name", name); put("args", args) }.toString())
                }.isSuccess
                if (sent) {
                    val answer = kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) { deferred.await() }
                    if (answer != null || deferred.isCompleted) return answer
                    // No answer over the socket: it no longer carries messages; back to CDP from now on.
                    if (socket === direct) {
                        docksideLog().info("Runtime socket ${if (forMirror) "mirror" else "main"}: $name not answered, back to CDP")
                        socket = null
                        direct.close()
                        // A busy app (a reload, a long render) answers late: the socket is tried again later.
                        scope.launch {
                            delay(5000)
                            val cdp = client
                            if (socket == null && cdp != null && cdp.connected.value) openSocket(cdp)
                        }
                    }
                    throw IllegalStateException("$name was not answered in $timeoutMillis ms")
                }
            }
            val now = withTimeout(timeoutMillis) { evaluate("globalThis.$GLOBAL.callAsync($id, ${JsonPrimitive(name)}, $args)") }
            // A synchronous answer comes back in the evaluation itself (much sooner than a message).
            if (now is JsonObject && now["sync"].str() == "true") {
                now["error"].str()?.let { throw IllegalStateException(it) }
                return now["value"]?.takeUnless { it is JsonNull }
            }
            return withTimeout(timeoutMillis) { deferred.await() }
        } finally {
            pendingCalls.remove(id)
        }
    }

    private fun completeCall(payload: JsonElement) {
        val o = payload as? JsonObject ?: return
        val id = o["callId"].str()?.toIntOrNull() ?: return
        val deferred = pendingCalls.remove(id) ?: return
        val error = o["error"].str()
        if (error != null) deferred.completeExceptionally(IllegalStateException(error)) else deferred.complete(o["value"])
    }

    private fun disconnect() {
        socketKey?.let { RuntimeSockets.getInstance().forget(it) }
        socketKey = null
        socket?.close()
        socket = null
        client?.close()
        client = null
        _state.value = BridgeState.Disconnected
    }

    override fun close() {
        disconnect()
        // The IDE or project is closing: the port forwards go too (briefly waited for, as nothing runs after).
        val left = reversed.values.toList()
        reversed.clear()
        if (left.isNotEmpty()) runCatching {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(3000) { left.forEach { (adb, port) -> runCatching { adb.removeReverse(port) } } }
            }
        }
    }

    companion object {
        const val BINDING = "__dockside"
        const val GLOBAL = "__DOCKSIDE_RUNTIME__"
        private const val PROBE_TIMEOUT = 3000L
        private const val MAX_SOCKET_FAILURES = 3
    }
}

/** The app on the selected device. */
class RuntimeBridge(ctx: DocksideContext) : AppBridge(ctx, forMirror = false) {
    companion object : ServiceKey<RuntimeBridge>(::RuntimeBridge) {
        const val BINDING = AppBridge.BINDING
        const val GLOBAL = AppBridge.GLOBAL
    }
}

/** The app on the mirrored device (Mirror to Another Device): connected only while mirroring. */
class MirrorBridge(ctx: DocksideContext) : AppBridge(ctx, forMirror = true) {
    companion object : ServiceKey<MirrorBridge>(::MirrorBridge) {
    }
}
