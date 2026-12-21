package dev.dockside.project

import dev.dockside.core.process.ManagedProcess
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.settings.BuildMode
import dev.dockside.core.settings.remembered
import dev.dockside.core.host.docksideLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletionStage
import kotlin.time.Duration.Companion.minutes

sealed interface MetroState {
    data object Stopped : MetroState
    data class Starting(val port: Int) : MetroState
    data class Running(val port: Int) : MetroState
    data class Failed(val message: String) : MetroState
}

/** Runs the project's bundler (Metro, through Expo CLI or the React Native CLI). */
class MetroService(private val ctx: DocksideContext) : AutoCloseable {
    private val scope: CoroutineScope get() = ctx.scope

    private val _state = MutableStateFlow<MetroState>(MetroState.Stopped)
    val state: StateFlow<MetroState> = _state.asStateFlow()

    /** The running bundler process; the UI attaches a console to it. */
    private val _process = MutableStateFlow<ManagedProcess?>(null)
    val process: StateFlow<ManagedProcess?> = _process.asStateFlow()


    /** The bundler's most recent output, for diagnostics. */
    private val outputTail = ArrayDeque<String>()

    fun outputTail(): String = synchronized(outputTail) { outputTail.joinToString("") }

    val port: Int? get() = when (val s = _state.value) {
        is MetroState.Running -> s.port
        is MetroState.Starting -> s.port
        else -> null
    }

    /**
     * Returns the port of this project's bundler, starting one if needed. A bundler already serving
     * this project is reused wherever it runs (8081-8181, e.g. started in a terminal); otherwise one
     * is started on the developer's port, or on a free port (the last automatic one when free), so
     * several projects open in several IDE windows each get their own.
     */
    suspend fun ensureRunning(app: RnProject): Int = starting.withLock { ensureRunningLocked(app) }

    /** One start at a time: a restart after the bundler went away and a Run must not start two. */
    private val starting = kotlinx.coroutines.sync.Mutex()

    private suspend fun ensureRunningLocked(app: RnProject): Int {
        val lan = lanHostForSelected()
        deviceHost = lan
        // The app config (extra, name…) is served with the bundle: a bundler of ours started for
        // another flavour is restarted. One started outside Dockside is reused as it is.
        // A physical device reaches the bundler over the network: one listening on this Mac only
        // (`--localhost`, started for a simulator or Android) is restarted with `--lan` if ours,
        // and refused if started outside Dockside.
        val flavor = FlavorService.getInstance(ctx).current()
        val previous = (_state.value as? MetroState.Running)?.let {
            if (isAlive(it.port) && (_process.value == null || startedFlavor == flavor?.name)) {
                if (reachable(it.port, app, lan)) return it.port
                if (_process.value == null) throw unreachable(it.port, lan!!)
                docksideLog().info("The bundler on port ${it.port} listens on this Mac only; restarting it for the network ($lan)")
            }
            it.port
        }
        val ours = _process.value != null
        stop()
        // Restarting ours (another flavour): give its port back first, so the new one takes the same.
        if (ours && previous != null) {
            withTimeoutOrNull(10_000) { while (isAlive(previous)) delay(250) }
            // Still answering: found again below, it would be taken for one started outside Dockside.
            if (isAlive(previous)) throw IllegalStateException("The bundler on port $previous did not stop within 10 seconds. Stop it and run again.")
        }
        val settings = ctx.settings.state
        val explicit = settings.metroPort.takeIf { it > 0 }
        val existing = if (explicit != null) explicit.takeIf { servesApp(probe(it), app) } else discover(app, ctx.remembered.autoMetroPort)
        if (existing != null) {
            if (!reachable(existing, app, lan)) throw unreachable(existing, lan!!)
            _state.value = MetroState.Running(existing)
            _note.value = "Using the bundler already running on port $existing for this app (started outside Dockside): " +
                "its output is in the terminal that started it. Stop it to have Dockside run its own."
            docksideLog().info("Reusing the bundler on port $existing for ${app.root}")
            watchExternal(app, existing)
            return existing
        }
        val port = if (explicit != null) {
            probe(explicit)?.let { root ->
                val message = "Port $explicit is used by a bundler for ${root.ifEmpty { "another project" }}. Stop it or change the port in Dockside settings."
                _state.value = MetroState.Failed(message)
                throw IllegalStateException(message)
            }
            explicit
        } else {
            choosePort(ctx.remembered.autoMetroPort).also { ctx.remembered.autoMetroPort = it }
        }
        _note.value = null
        _state.value = MetroState.Starting(port)
        val commands = NodeCommands(ctx, app)
        // No CI=1 here: it puts Metro in CI mode, which disables file watching and Fast Refresh.
        // Without a TTY, the CLIs are non-interactive anyway.
        // `--localhost` binds to whatever "localhost" resolves to first; with recent Node that can be
        // ::1 only, which neither Dockside (127.0.0.1) nor the app (RCT_jsLocation 127.0.0.1) reach.
        // IPv4 first keeps the bundler on 127.0.0.1; the project's own NODE_OPTIONS come after (and win).
        val nodeOptions = listOfNotNull("--dns-result-order=ipv4first", (settings.metroEnv["NODE_OPTIONS"] ?: System.getenv("NODE_OPTIONS"))?.takeIf { it.isNotBlank() })
            .joinToString(" ")
        val env = mapOf("RCT_METRO_PORT" to port.toString(), "EXPO_NO_TELEMETRY" to "1") + flavor?.env.orEmpty() + settings.metroEnv + ("NODE_OPTIONS" to nodeOptions)
        startedFlavor = flavor?.name
        val line = when (bundlerMode(app)) {
            // A physical iPhone reaches the bundler over the network; simulators and adb (reverse) use localhost.
            BuildMode.EXPO -> if (lan != null) {
                commands.script(commands.expoCli, "start", "--port", port.toString(), "--lan", env = env)
            } else {
                commands.script(commands.expoCli, "start", "--port", port.toString(), "--localhost", env = env)
            }
            else -> commands.script(commands.reactNativeCli, "start", "--port", port.toString(), env = env)
        }
        // Stopped softly: SIGINT lets Metro shut its watchers down.
        val handler = line.process(stopSoftly = true)
        outputTail.clear()
        val log = RunLog.start(ctx, "metro", line.commandLineString)
        handler.addListener(object : ManagedProcess.Listener {
            override fun onOutput(stream: ManagedProcess.Stream, text: String) {
                if (stream != ManagedProcess.Stream.SYSTEM) log.append(text)
                synchronized(outputTail) {
                    outputTail.addLast(text)
                    while (outputTail.size > 60) outputTail.removeFirst()
                }
            }

            override fun onExit(exitCode: Int) {
                log.close(exitCode)
                if (_process.value === handler) {
                    _process.value = null
                    if (_state.value !is MetroState.Stopped) {
                        _state.value = MetroState.Failed("The bundler exited with code $exitCode. See the Metro output.")
                        restartAfterExit(app)
                    }
                }
            }
        })
        _process.value = handler
        try {
            withContext(Dispatchers.IO) { handler.start() }
        } catch (e: Exception) {
            _process.value = null
            log.close(null)
            throw e
        }
        val ready = withTimeoutOrNull(3.minutes) {
            while (!isAlive(port)) {
                if (handler.isTerminated) return@withTimeoutOrNull false
                delay(500)
            }
            true
        }
        if (ready != true) {
            val message = "The bundler did not start on port $port. See the Metro output or ${log.file.path}."
            docksideLog().warn("$message Command: ${line.commandLineString}\nOutput:\n${outputTail()}")
            _state.value = MetroState.Failed(message)
            throw IllegalStateException(message)
        }
        if (!reachable(port, app, lan)) {
            val message = "The bundler started on port $port but does not answer at $lan:$port, where the device looks for it. " +
                "Check that the Mac's firewall lets node accept incoming connections."
            docksideLog().warn("$message Command: ${line.commandLineString}")
            stop()
            _state.value = MetroState.Failed(message)
            throw IllegalStateException(message)
        }
        _state.value = MetroState.Running(port)
        return port
    }

    /**
     * Where the device of the last start reaches the bundler: this Mac's network address for a
     * physical iPhone or iPad, null for localhost (simulators, and Android through adb reverse).
     */
    @Volatile var deviceHost: String? = null
        private set

    /** This Mac's network address when the selected device is a physical iPhone or iPad; null otherwise. */
    private fun lanHostForSelected(): String? {
        val device = dev.dockside.device.DeviceManager.getInstance(ctx).selected.value ?: return null
        if (!dev.dockside.device.ios.Devicectl.isPhysical(device)) return null
        return dev.dockside.device.ios.Devicectl.macAddress()
            ?: throw IllegalStateException("This Mac has no local network address, so ${device.name} cannot reach the bundler. Connect the Mac to the same Wi-Fi as the device.")
    }

    /** Whether the bundler on [port] serves [app] where the device reaches it ([lan], or localhost when null). */
    internal suspend fun reachable(port: Int, app: RnProject, lan: String?): Boolean =
        lan == null || servesApp(probe(port, lan), app)

    private fun unreachable(port: Int, lan: String): IllegalStateException {
        val message = "The bundler on port $port was started outside Dockside and listens on this Mac only: a physical device cannot reach it at $lan:$port. " +
            "Stop it, or start it with `npx expo start --lan`."
        docksideLog().info(message)
        return IllegalStateException(message)
    }

    /** The flavour our bundler was started with. */
    @Volatile private var startedFlavor: String? = null

    private val recentRestarts = ArrayDeque<Long>()

    /**
     * The bundler exited without being stopped (killed, crashed): start it again on the same port,
     * where the app reconnects by itself. Gives up after 3 restarts within a minute.
     */
    private fun restartAfterExit(app: RnProject) {
        val now = System.currentTimeMillis()
        synchronized(recentRestarts) {
            while (recentRestarts.isNotEmpty() && now - recentRestarts.first() > 60_000) recentRestarts.removeFirst()
            if (recentRestarts.size >= 3) return
            recentRestarts.addLast(now)
        }
        scope.launch {
            delay(1000)
            if (_state.value !is MetroState.Failed) return@launch
            docksideLog().info("The bundler exited unexpectedly; starting it again")
            runCatching { ensureRunning(app) }.onFailure { docksideLog().warn("Could not restart the bundler", it) }.onSuccess { reconnectApp() }
        }
    }

    /**
     * After the bundler came back on its own: an app that lost it while starting shows "Could not
     * connect" and does not try again, so it is launched again if it has not reconnected.
     */
    private suspend fun reconnectApp() {
        val runner = AppRunner.getInstance(ctx)
        if (runner.state.value !is RunState.Launched) return
        val bridge = dev.dockside.runtime.RuntimeBridge.getInstance(ctx)
        val back = withTimeoutOrNull(8_000) {
            while (bridge.state.value !is dev.dockside.runtime.BridgeState.Connected) delay(500)
            true
        }
        if (back == true) return
        docksideLog().info("The app did not reconnect to the restarted bundler; launching it again")
        runCatching { runner.relaunch() }.onFailure { docksideLog().info("Could not relaunch the app", it) }
    }

    private var externalWatch: kotlinx.coroutines.Job? = null

    private val _note = MutableStateFlow<String?>(null)
    /** Why the Metro tab has no output of its own (a bundler started outside Dockside is reused). */
    val note: StateFlow<String?> = _note.asStateFlow()

    /**
     * A reused bundler (started elsewhere) is not ours to monitor through a process handle: poll it,
     * and if it goes away start our own on the same port, which the app reconnects to by itself.
     */
    private fun watchExternal(app: RnProject, port: Int) {
        externalWatch?.cancel()
        externalWatch = scope.launch {
            var misses = 0
            while (_state.value == MetroState.Running(port) && _process.value == null) {
                delay(2000)
                misses = if (isAlive(port)) 0 else misses + 1
                if (misses >= 2) {
                    docksideLog().info("The bundler on port $port stopped; starting one")
                    _state.value = MetroState.Stopped
                    // Not in this job: starting stops the watch (this job), which would cancel the start.
                    scope.launch { runCatching { ensureRunning(app) }.onFailure { docksideLog().warn("Could not restart the bundler", it) }.onSuccess { reconnectApp() } }
                    break
                }
            }
        }
    }

    /**
     * How the bundler starts: as the builds do, except that custom build commands only replace the native build,
     * so an Expo app keeps `expo start` (the React Native CLI's `start` is not there in an Expo app).
     */
    fun bundlerMode(app: RnProject): BuildMode = when (val mode = effectiveMode(app)) {
        BuildMode.CUSTOM -> if (app.kind == ProjectKind.EXPO) BuildMode.EXPO else BuildMode.REACT_NATIVE_CLI
        else -> mode
    }

    fun effectiveMode(app: RnProject): BuildMode {
        val mode = ctx.settings.state.buildMode
        return when {
            mode != BuildMode.AUTO -> mode
            app.kind == ProjectKind.EXPO -> BuildMode.EXPO
            else -> BuildMode.REACT_NATIVE_CLI
        }
    }

    /** The last automatic port when it is free, else the first free one from 8081. */
    internal fun choosePort(preferred: Int): Int {
        if (preferred > 0 && isFree(preferred)) return preferred
        return (8081..8181).firstOrNull(::isFree) ?: ServerSocket(0).use { it.localPort }
    }

    /**
     * Free means nothing accepts connections there and it can be bound. Binding alone is not
     * enough on macOS: with address reuse a wildcard bind succeeds next to a bundler listening on
     * 127.0.0.1 or ::1 only (as `expo start --localhost` does).
     */
    private fun isFree(port: Int): Boolean {
        val listening = listOf("127.0.0.1", "::1").any { host ->
            runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 200); true } }.getOrDefault(false)
        }
        return !listening && runCatching { ServerSocket(port).use { true } }.getOrDefault(false)
    }

    /** The port of a bundler already serving [app] (checked first at [preferred]), if any. */
    internal suspend fun discover(app: RnProject, preferred: Int): Int? = kotlinx.coroutines.coroutineScope {
        val ports = (listOf(preferred).filter { it > 0 } + (8081..8181)).distinct()
        val answers = ports.map { port -> async(Dispatchers.IO) { port to probe(port) } }.awaitAll()
        answers.firstOrNull { (_, root) -> servesApp(root, app) }?.first
    }

    /** Whether a bundler's reported project root is [app] (bundlers that do not say are not claimed). */
    private fun servesApp(root: String?, app: RnProject): Boolean =
        !root.isNullOrEmpty() && runCatching { java.io.File(root).canonicalPath == app.root.canonicalPath }.getOrDefault(false)

    suspend fun isAlive(port: Int): Boolean = probe(port) != null

    /**
     * Null when no bundler answers on [port]; otherwise the project root it reports
     * (`X-React-Native-Project-Root`), or an empty string if it does not say.
     */
    suspend fun probe(port: Int, host: String = "127.0.0.1"): String? {
        val plain = runCatching { status(URI("http://$host:$port/status")) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        plain.getOrNull()?.let { MetroHttp.remember(port, secure = false); return it }
        // A bundler with `server.tls` closes a plain request: ask again over HTTPS.
        if (plain.exceptionOrNull()?.let(MetroHttp::mayBeTls) != true) return null
        return runCatching { status(URI("https://$host:$port/status")) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()?.also { MetroHttp.remember(port, secure = true) }
    }

    /** The project root a bundler reports at [uri], empty if it does not say; null for another server. */
    private suspend fun status(uri: URI): String? {
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build()
        val response = MetroHttp.clientFor(uri).sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        return if (response.body().trim() != "packager-status:running") null
        else response.headers().firstValue("X-React-Native-Project-Root").orElse("")
    }

    /** Sends a message to every app connected to the bundler (`reload`, `devMenu`). */
    suspend fun broadcast(method: String): Boolean {
        val port = (_state.value as? MetroState.Running)?.port ?: return false
        return runCatching {
            val uri = URI("${MetroHttp.socketBase(port)}/message")
            val socket = MetroHttp.clientFor(uri).newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .buildAsync(uri, object : WebSocket.Listener {
                    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                        webSocket.request(1)
                        return null
                    }
                }).await()
            socket.sendText("""{"version":2,"method":"$method"}""", true).await()
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").await()
            true
        }.onFailure { docksideLog().info("Metro broadcast $method failed", it) }.getOrDefault(false)
    }

    fun stop() {
        externalWatch?.cancel()
        externalWatch = null
        val handler = _process.value
        _process.value = null
        _state.value = MetroState.Stopped
        handler?.stop()
    }

    override fun close() = stop()

    companion object : ServiceKey<MetroService>(::MetroService) {
    }
}
