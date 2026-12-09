package dev.dockside.network

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.project.MetroService
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Network conditions and mocks. While any is set, the app's requests (fetch and XMLHttpRequest) go
 * through a small proxy in the IDE, which adds latency, limits bandwidth, drops requests (offline,
 * packet loss), answers them from mock rules, or holds them at a breakpoint until continued.
 */
class NetworkLabService(private val ctx: DocksideContext) : AutoCloseable {
    private val scope: CoroutineScope get() = ctx.scope

    /** A throttling profile: added latency (ms each way, as one delay), download speed (kbit/s, 0: unlimited). */
    enum class Profile(val label: String, val latencyMs: Int, val downKbps: Int, val offline: Boolean = false) {
        NONE("No throttling", 0, 0),
        FAST_4G("Fast 4G", 40, 9000),
        G4("4G", 100, 4000),
        G3("3G", 300, 750),
        SLOW_3G("Slow 3G", 400, 400),
        EDGE("EDGE", 840, 240),
        OFFLINE("Offline", 0, 0, offline = true),
        ;

        override fun toString() = label
    }

    /** What to do with requests whose URL contains [url] (and, if set, use [method]). */
    data class Rule(
        val url: String,
        val method: String? = null,
        val action: Action = Action.MOCK,
        val status: Int = 200,
        val body: String = "",
        val contentType: String = "application/json",
        val delayMs: Int = 0,
    ) {
        enum class Action { MOCK, FAIL, PAUSE }

        fun matches(method: String, url: String) = url.contains(this.url) && (this.method == null || this.method.equals(method, true))
    }

    /** A request held at a breakpoint: continue it (to the server, or with a mock) or make it fail. */
    class Paused(val id: Int, val method: String, val url: String, val time: Long) {
        internal val decision = CompletableFuture<Boolean>()
    }

    /** What the proxy did with a request (for the panel and tests). */
    data class Handled(val time: Long, val method: String, val url: String, val outcome: String, val millis: Long)

    private val _profile = MutableStateFlow(Profile.NONE)
    val profile: StateFlow<Profile> = _profile.asStateFlow()

    private val _loss = MutableStateFlow(0)

    /** Share of requests dropped (0..100). */
    val loss: StateFlow<Int> = _loss.asStateFlow()

    private val _rules = MutableStateFlow<List<Rule>>(emptyList())
    val rules: StateFlow<List<Rule>> = _rules.asStateFlow()

    private val _paused = MutableStateFlow<List<Paused>>(emptyList())
    val paused: StateFlow<List<Paused>> = _paused.asStateFlow()

    private val _handled = MutableStateFlow<List<Handled>>(emptyList())
    val handled: StateFlow<List<Handled>> = _handled.asStateFlow()

    private var server: HttpServer? = null
    private var nextPaused = 1
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(15)).build()

    init {
        RuntimeBridge.getInstance(ctx).onConnect { push() }
        // Also into a new JS context on the same connection (a reload): its runtime says "ready".
        scope.launch { RuntimeBridge.getInstance(ctx).messages.collect { if (it.type == "ready" && active) push() } }
    }

    val active: Boolean get() = _profile.value != Profile.NONE || _loss.value > 0 || _rules.value.isNotEmpty()

    fun setProfile(profile: Profile) {
        _profile.value = profile
        scope.launch { push() }
    }

    fun setLoss(percent: Int) {
        _loss.value = percent.coerceIn(0, 100)
        scope.launch { push() }
    }

    fun setRules(rules: List<Rule>) {
        _rules.value = rules
        scope.launch { push() }
    }

    /** Releases a held request: on to the server ([proceed]) or failed. */
    fun release(paused: Paused, proceed: Boolean) {
        paused.decision.complete(proceed)
        _paused.value = _paused.value - paused
    }

    /** Tells the app where to send its requests (the proxy while anything is set; directly otherwise). */
    suspend fun push() {
        val bridge = RuntimeBridge.getInstance(ctx)
        if (!active) {
            runCatching { bridge.call("netConditions", buildJsonObject { put("proxy", kotlinx.serialization.json.JsonNull) }) }
            return
        }
        val port = ensureServer()
        val device = DeviceManager.getInstance(ctx).selected.value
        // The device reaches the proxy on its own "localhost": Android through adb reverse.
        if (device?.platform == DevicePlatform.ANDROID) runCatching { DeviceManager.getInstance(ctx).android.adbFor(device)?.reverse(port) }
        val metro = MetroService.getInstance(ctx).port
        val exclude = listOfNotNull(metro?.let { "localhost:$it" }, metro?.let { "127.0.0.1:$it" }, metro?.let { "10.0.2.2:$it" }, "localhost:$port", "127.0.0.1:$port")
        runCatching {
            bridge.call("netConditions", buildJsonObject {
                put("proxy", "http://localhost:$port")
                put("exclude", JsonArray(exclude.map { JsonPrimitive(it) }))
            })
        }.onFailure { docksideLog().info("Could not set network conditions", it) }
    }

    @Synchronized
    private fun ensureServer(): Int {
        server?.let { return it.address.port }
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 64)
        s.executor = Executors.newCachedThreadPool { r -> Thread(r, "Dockside network proxy").apply { isDaemon = true } }
        s.createContext("/p") { exchange -> runCatching { handle(exchange) }.onFailure { docksideLog().info("Proxy error", it); exchange.close() } }
        s.start()
        server = s
        return s.address.port
    }

    private fun handle(exchange: HttpExchange) {
        val started = System.currentTimeMillis()
        val target = exchange.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("u=") }?.substring(2)?.let { URLDecoder.decode(it, Charsets.UTF_8) }
        val method = exchange.requestMethod
        if (target == null) {
            exchange.sendResponseHeaders(400, -1)
            exchange.close()
            return
        }
        fun record(outcome: String) {
            _handled.value = (_handled.value + Handled(started, method, target, outcome, System.currentTimeMillis() - started)).takeLast(200)
        }
        // A dropped connection: the app sees a network error ("Network request failed").
        fun drop(outcome: String) {
            record(outcome)
            exchange.close()
        }
        val profile = _profile.value
        if (profile.offline) return drop("offline")
        if (_loss.value > 0 && Math.random() * 100 < _loss.value) return drop("lost")
        var rule = _rules.value.firstOrNull { it.matches(method, target) }
        if (rule?.action == Rule.Action.PAUSE) {
            val paused = Paused(nextPaused++, method, target, started)
            _paused.value = _paused.value + paused
            val proceed = runCatching { paused.decision.get(5, TimeUnit.MINUTES) }.getOrDefault(false)
            _paused.value = _paused.value - paused
            if (!proceed) return drop("failed at breakpoint")
            // Continued: the request goes on (another rule, or the server).
            rule = _rules.value.firstOrNull { it.action != Rule.Action.PAUSE && it.matches(method, target) }
        }
        if (rule?.action == Rule.Action.FAIL) {
            if (rule.delayMs > 0) Thread.sleep(rule.delayMs.toLong())
            return drop("failed by rule")
        }
        if (profile.latencyMs > 0) Thread.sleep(profile.latencyMs.toLong())
        if (rule?.action == Rule.Action.MOCK) {
            if (rule.delayMs > 0) Thread.sleep(rule.delayMs.toLong())
            val body = rule.body.toByteArray()
            exchange.responseHeaders.add("Content-Type", rule.contentType)
            exchange.responseHeaders.add("X-Dockside-Mock", "1")
            exchange.sendResponseHeaders(rule.status, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.use { write(it, body, profile.downKbps) }
            record("mocked ${rule.status}")
            return
        }
        // To the server.
        val requestBody = exchange.requestBody.readAllBytes()
        val builder = HttpRequest.newBuilder(URI(target)).timeout(Duration.ofSeconds(60))
            .method(method, if (requestBody.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(requestBody))
        exchange.requestHeaders.forEach { (name, values) ->
            if (name.lowercase() !in RESTRICTED) values.forEach { runCatching { builder.header(name, it) } }
        }
        val response = runCatching { http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray()) }.getOrElse {
            return drop("server unreachable: ${it.message}")
        }
        response.headers().map().forEach { (name, values) ->
            if (name.lowercase() !in RESTRICTED && name != ":status") values.forEach { exchange.responseHeaders.add(name, it) }
        }
        val body = response.body()
        exchange.sendResponseHeaders(response.statusCode(), if (body.isEmpty()) -1 else body.size.toLong())
        exchange.responseBody.use { write(it, body, profile.downKbps) }
        record(if (profile == Profile.NONE) "passed" else "throttled (${profile.label})")
    }

    /** Writes [body] at [kbps] kilobits per second (0: at once). */
    private fun write(out: java.io.OutputStream, body: ByteArray, kbps: Int) {
        if (kbps <= 0) {
            out.write(body)
            return
        }
        val bytesPerSecond = kbps * 1000 / 8
        val chunk = (bytesPerSecond / 10).coerceAtLeast(256)
        var offset = 0
        while (offset < body.size) {
            val n = minOf(chunk, body.size - offset)
            out.write(body, offset, n)
            out.flush()
            offset += n
            Thread.sleep(1000L * n / bytesPerSecond)
        }
    }

    override fun close() {
        _paused.value.forEach { it.decision.complete(false) }
        server?.stop(0)
        server = null
    }

    companion object : ServiceKey<NetworkLabService>(::NetworkLabService) {
        /** Headers the HTTP client sets itself, or that describe the connection to the proxy. */
        private val RESTRICTED = setOf("host", "connection", "content-length", "transfer-encoding", "upgrade", "expect", "keep-alive", "te", "trailer", "proxy-connection")
    }
}
