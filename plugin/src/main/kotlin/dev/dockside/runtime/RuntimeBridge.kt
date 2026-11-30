package dev.dockside.runtime

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.dockside.cdp.CdpClient
import dev.dockside.cdp.CdpEvent
import dev.dockside.cdp.InspectorTarget
import dev.dockside.cdp.InspectorTargets
import dev.dockside.cdp.Symbolicator
import dev.dockside.cdp.str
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
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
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
 * injects the Dockside runtime into every JS context and relays its messages.
 */
@Service(Service.Level.PROJECT)
class RuntimeBridge(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val _state = MutableStateFlow<BridgeState>(BridgeState.Disconnected)
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<CdpEvent>(extraBufferCapacity = 4096, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Every CDP event from the app (console, exceptions, network...). */
    val events: SharedFlow<CdpEvent> = _events.asSharedFlow()

    private val _messages = MutableSharedFlow<RuntimeMessage>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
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
            DeviceManager.getInstance(project).selected.collect { device ->
                val id = device?.id
                if (previous != null && id != previous) client?.close()
                previous = id
            }
        }
        scope.launch {
            MetroService.getInstance(project).state.collectLatest { metro ->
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
                thisLogger().info("Runtime connection failed", e)
                disconnect()
            }
            delay(1500)
        }
    }

    private suspend fun findTarget(port: Int): InspectorTarget? {
        val targets = runCatching { InspectorTargets.list(port) }.getOrDefault(emptyList())
        val devices = DeviceManager.getInstance(project)
        val device = devices.selected.value
        val identity = AppRunner.getInstance(project).identity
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
        val adb = DeviceManager.getInstance(project).android.adbFor(device) ?: return null
        val model = adb.shell("getprop", "ro.product.model").stdout.trim().takeIf { it.isNotEmpty() } ?: return null
        androidModels[device.id] = model
        return model
    }

    private suspend fun connect(target: InspectorTarget, port: Int) {
        val cdp = CdpClient.connect(target.webSocketUrl)
        client = cdp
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
        hooks.forEach { hook -> runCatching { hook(cdp) }.onFailure { thisLogger().info("Connect hook failed", it) } }
    }

    private suspend fun inject(cdp: CdpClient) {
        runCatching {
            cdp.send("Runtime.evaluate", buildJsonObject {
                put("expression", runtimeSource)
                put("silent", true)
            })
        }.onFailure { thisLogger().info("Runtime injection failed", it) }
    }

    private suspend fun onBinding(params: JsonObject) {
        if (params["name"].str() != BINDING) return
        val payload = params["payload"].str() ?: return
        val message = runCatching { CdpClient.json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
        val type = message["type"].str() ?: return
        val body = message["payload"] ?: JsonNull
        if (type == "result") completeCall(body) else _messages.emit(RuntimeMessage(type, body))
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
        val id = nextCallId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement?>()
        pendingCalls[id] = deferred
        try {
            evaluate("globalThis.$GLOBAL.callAsync($id, ${JsonPrimitive(name)}, $args)")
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
        client?.close()
        client = null
        _state.value = BridgeState.Disconnected
    }

    override fun dispose() = disconnect()

    companion object {
        const val BINDING = "__dockside"
        const val GLOBAL = "__DOCKSIDE_RUNTIME__"
        fun getInstance(project: Project): RuntimeBridge = project.service()
    }
}
