package dev.dockside.device

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.device.android.AndroidDeviceProvider
import dev.dockside.device.ios.IosDeviceProvider
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Owns the device list, the selected device and its live session for one project. */
class DeviceManager internal constructor(private val ctx: DocksideContext, only: List<DeviceProvider>?) : AutoCloseable {
    constructor(ctx: DocksideContext) : this(ctx, null)

    val scope: CoroutineScope get() = ctx.scope

    val ios = IosDeviceProvider()
    val android = AndroidDeviceProvider()
    /** The constructor's `only` replaces both platforms, for tests. */
    private val providers: List<DeviceProvider> = only ?: listOf(ios, android)

    private val _devices = MutableStateFlow<List<DeviceDescriptor>>(emptyList())
    val devices: StateFlow<List<DeviceDescriptor>> = _devices.asStateFlow()

    private val _problems = MutableStateFlow<List<String>>(emptyList())
    /** Why a platform is unavailable (missing Xcode, missing SDK...). */
    val problems: StateFlow<List<String>> = _problems.asStateFlow()

    private val _selected = MutableStateFlow<DeviceDescriptor?>(null)
    val selected: StateFlow<DeviceDescriptor?> = _selected.asStateFlow()

    private val _session = MutableStateFlow<DeviceSession?>(null)
    val session: StateFlow<DeviceSession?> = _session.asStateFlow()

    /**
     * The orientation a session was turned to through [turn]; another session starts in portrait. Written only by
     * the input queue, after the device took the rotation, so it follows the order the device turned in.
     */
    @Volatile private var turned: Pair<DeviceSession, Orientation>? = null

    private fun orientationOf(session: DeviceSession?): Orientation =
        turned?.takeIf { it.first === session }?.second ?: Orientation.PORTRAIT

    /** The current session's orientation, as last turned through [turn] (portrait until then). */
    val orientation: Orientation
        get() = orientationOf(_session.value)

    /** Turns the current session's device to [orientation]; see [turn]. */
    fun rotate(orientation: Orientation): Deferred<Orientation> = turn { orientation }

    /**
     * Turns the current session's device to what [next] makes of its orientation, so the panel's Rotate, the agents'
     * rn_rotate, the daemon and the audits all start from the same one. [next] runs in the input queue, after earlier
     * rotations: two quarter turns asked at once make two turns. The orientation is remembered only once the device
     * took it; the result completes then, or fails with the device's error.
     */
    fun turn(next: (Orientation) -> Orientation): Deferred<Orientation> {
        val done = CompletableDeferred<Orientation>()
        if (_session.value == null) {
            done.completeExceptionally(IllegalStateException("No device is running."))
            return done
        }
        var target: Orientation? = null
        input { session ->
            // The mirrored device (MirrorService) follows the main one's turn.
            if (session !== _session.value) {
                target?.let { session.rotate(it) }
                return@input
            }
            val to = next(orientationOf(session))
            target = to
            try {
                session.rotate(to)
            } catch (e: Exception) {
                done.completeExceptionally(e)
                throw e
            }
            turned = session to to
            done.complete(to)
        }
        return done
    }

    /** Folds the current session's device to [angle], after the input before it. Completes once it did, or fails with why not. */
    fun fold(angle: Int): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        val wanted = _session.value
        if (wanted == null) {
            done.completeExceptionally(IllegalStateException("No device is running."))
            return done
        }
        // Another device, or none, was chosen before its turn came.
        val gone = scope.launch {
            _session.first { it !== wanted }
            done.completeExceptionally(IllegalStateException("${wanted.device.name} is no longer shown."))
        }
        done.invokeOnCompletion { gone.cancel() }
        input(mirror = false) { session ->
            if (session !== wanted) return@input
            try {
                session.fold(angle)
                done.complete(Unit)
            } catch (e: Exception) {
                done.completeExceptionally(e)
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
        }
        return done
    }

    /** The size the device panel paints the main screen at, in device pixels. */
    @Volatile private var panelViewport: Pair<Int, Int>? = null
    /** Larger frames asked for (a recording, the instant replay): the longest side each needs. */
    private val longSideRequests = java.util.concurrent.ConcurrentHashMap<Any, Int>()

    /** Where the panel paints the main screen; the stream is sized to it, or larger when asked ([requestLongSide]). */
    fun setViewport(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        panelViewport = width to height
        applyViewport()
    }

    /**
     * Frames of the main screen at least [pixels] on their long side (capped at the device's own
     * size) until the returned handle is closed: what a recording keeps should not depend on how
     * large the panel happens to be.
     */
    fun requestLongSide(pixels: Int): AutoCloseable {
        val key = Any()
        longSideRequests[key] = pixels
        applyViewport()
        return AutoCloseable {
            if (longSideRequests.remove(key) != null) applyViewport()
        }
    }

    private fun applyViewport() {
        val (w, h) = viewportFor(panelViewport ?: return, longSideRequests.values.maxOrNull() ?: 0)
        _session.value?.setViewportSize(w, h)
    }

    /** A long-running operation in progress ("Booting iPhone 18 Pro..."), or null. */
    private val _activity = MutableStateFlow<String?>(null)
    val activity: StateFlow<String?> = _activity.asStateFlow()

    private val selectionMutex = Mutex()

    /** Held from a finger down to its going up by what presses for agents: the device has one finger for all of them. */
    val finger = Mutex()
    @Volatile private var selectJob: Job? = null

    /** Input is applied strictly in order (a touch's down/move/up must not be reordered). */
    private val input = Channel<Pair<suspend (DeviceSession) -> Unit, Boolean>>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((action, mirror) in input) {
                val session = _session.value ?: continue
                try {
                    action(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    docksideLog().info("Device input failed", e)
                }
                // The same input on the mirrored device (positions are fractions of the screen); taps are
                // mirrored by element instead, by the device panel (MirrorService).
                if (!mirror) continue
                val mirrored = _mirror.value ?: continue
                try {
                    action(mirrored)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    docksideLog().info("Mirrored input failed", e)
                }
            }
        }
    }

    fun providerFor(platform: DevicePlatform): DeviceProvider = providers.first { it.platform == platform }

    /** Lists the devices again; with none selected, selects the one used last if it is running. */
    fun refresh(): Job = scope.launch(Dispatchers.IO) {
        val all = list()
        val current = _selected.value
        if (current == null) {
            val remembered = ctx.kv.get(LAST_DEVICE_KEY)
            all.firstOrNull { it.id == remembered && it.running }?.let { select(it) }
        } else {
            all.firstOrNull { it.id == current.id }?.let { _selected.value = it }
        }
    }

    /** The device with [id], listing them again when it isn't known. Selects nothing, unlike [refresh]. */
    suspend fun find(id: String): DeviceDescriptor? =
        _devices.value.firstOrNull { it.id == id } ?: withContext(Dispatchers.IO) { list() }.firstOrNull { it.id == id }

    /**
     * The [problems] as they are now: the devices are listed when they never were, and again when there was a problem
     * (it may be solved). Says so when that takes longer than [timeout], rather than repeat old problems. Selects nothing.
     */
    suspend fun currentProblems(timeout: Duration = CHECK_TIMEOUT): List<String> {
        if (listed && problems.value.isEmpty()) return emptyList()
        withTimeoutOrNull(timeout) { withContext(Dispatchers.IO) { list() } }
            ?: return listOf("the devices could not be listed within $timeout. Ask again in a moment.")
        return problems.value
    }

    /** Whether the devices were listed at least once: until then, no [problems] means nothing. */
    @Volatile private var listed = false

    private suspend fun list(): List<DeviceDescriptor> {
        val problems = mutableListOf<String>()
        val all = providers.flatMap { provider ->
            val reason = runCatching { provider.unavailableReason() }.getOrElse {
                if (it is CancellationException) throw it
                "${provider.platform.displayName}: ${it.message ?: it}"
            }
            if (reason != null) {
                docksideLog().info("${provider.platform.displayName} devices unavailable: $reason")
                problems += reason
                emptyList()
            } else {
                runCatching { provider.list() }.getOrElse {
                    if (it is CancellationException) throw it
                    // Not silent: the other platform's devices may hide it in the panel.
                    docksideLog().warn("Could not list ${provider.platform.displayName} devices", it)
                    problems += "${provider.platform.displayName}: ${it.message ?: it}"
                    emptyList()
                }
            }
        }
        _devices.value = all
        _problems.value = problems
        listed = true
        return all
    }

    /** Selects a device: boots it if needed and opens a streaming session. */
    fun select(device: DeviceDescriptor) {
        selectJob?.cancel()
        selectJob = scope.launch(Dispatchers.IO) {
            selectionMutex.withLock {
                closeSession()
                _selected.value = device
                ctx.kv.set(LAST_DEVICE_KEY, device.id)
                val provider = providerFor(device.platform)
                try {
                    // boot() is a no-op for a running device; the cached `running` flag may be stale.
                    _activity.value = if (device.running) "Connecting to ${device.name}…" else "Booting ${device.name}…"
                    val booted = provider.boot(device)
                    _selected.value = booted
                    _activity.value = "Connecting to ${device.name}…"
                    val session = provider.openSession(booted, scope)
                    _session.value = session
                    session.start()
                    refreshQuietly(booted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    docksideLog().warn("Could not open ${device.label}", e)
                    _session.value = dev.dockside.device.android.UnavailableSession(device, scope, e.message ?: e.toString())
                        .also { it.start() }
                } finally {
                    _activity.value = null
                }
            }
        }
    }

    /**
     * Selects [device] and waits until it streams or cannot be shown, and returns that status; null when neither
     * came within [timeout]. For the device that was already shown this is its new session's status, not that of
     * the one [select] is about to close.
     */
    suspend fun show(device: DeviceDescriptor, timeout: Duration): SessionStatus? {
        select(device)
        return withTimeoutOrNull(timeout) {
            var shown: SessionStatus? = null
            while (shown == null) {
                // Until the selection is done, the session is still the previous one.
                val selecting = selectJob
                selecting?.join()
                val status = session.value?.takeIf { it.device.id == device.id }?.status?.value
                // Another selection meanwhile: what was read may be the session it is about to close.
                if (selecting !== selectJob) continue
                if (status is SessionStatus.Streaming || status is SessionStatus.Failed) shown = status else delay(100)
            }
            shown
        }
    }

    /** Whether the selected device runs and is connected (false after it was shut down). */
    val isStarted: Boolean
        get() = _selected.value?.running == true && _session.value.let { it != null && it !is dev.dockside.device.android.UnavailableSession }

    /**
     * The selected device, started: one that was shut down (here or outside the IDE) is booted and
     * connected again. Null when no device is selected or it could not be started.
     */
    suspend fun startSelected(): DeviceDescriptor? {
        // The list may be stale: a device shut down in the simulator still reads as running.
        refresh().join()
        // A device being started already: wait for it instead of starting it again.
        selectJob?.join()
        val device = _selected.value ?: return null
        if (!isStarted) {
            select(device)
            selectJob?.join()
        }
        return _selected.value?.takeIf { isStarted }
    }

    private fun refreshQuietly(booted: DeviceDescriptor) {
        _devices.value = _devices.value.map { if (it.id == booted.id) booted else it }
    }

    fun shutdownSelected(): Job? {
        val device = _selected.value ?: return null
        return scope.launch(Dispatchers.IO) {
            selectionMutex.withLock {
                closeSession()
                _activity.value = "Shutting down ${device.name}…"
                try {
                    providerFor(device.platform).shutdown(device)
                } finally {
                    _activity.value = null
                }
            }
            refresh()
        }
    }

    /**
     * Shuts the selected device down, runs [whileShutDown] (changes the system only reads at boot)
     * and boots it again, reconnecting the device panel. Returns once the device streams again.
     */
    suspend fun restartSelected(reason: String, whileShutDown: suspend () -> Unit) {
        val device = _selected.value ?: error("No device is selected.")
        selectJob?.cancel()
        selectionMutex.withLock {
            closeSession()
            _activity.value = "Restarting ${device.name} $reason…"
            try {
                providerFor(device.platform).shutdown(device)
                whileShutDown()
            } finally {
                _activity.value = null
            }
        }
        select(device.copy(running = false))
        selectJob?.join()
    }

    private val _mirror = MutableStateFlow<DeviceSession?>(null)

    /** A second device shown next to the selected one, receiving the same input (null: none). */
    val mirror: StateFlow<DeviceSession?> = _mirror.asStateFlow()

    /** Shows [device] next to the selected one, with input mirrored to it (booted first if needed). */
    suspend fun startMirror(device: DeviceDescriptor): DeviceSession {
        stopMirror()
        val provider = providerFor(device.platform)
        val booted = if (device.running) device else provider.boot(device)
        val session = provider.openSession(booted, scope)
        session.start()
        _mirror.value = session
        return session
    }

    fun stopMirror() {
        _mirror.value?.close()
        _mirror.value = null
    }

    /** Queues an input action for the current session; actions run in submission order. */
    fun input(mirror: Boolean = true, action: suspend (DeviceSession) -> Unit) {
        input.trySend(action to mirror)
    }

    /** Input for the mirrored device only. */
    fun mirrorInput(action: suspend (DeviceSession) -> Unit) {
        scope.launch(Dispatchers.IO) { _mirror.value?.let { runCatching { action(it) } } }
    }

    private fun closeSession() {
        stopMirror()
        _session.value?.close()
        _session.value = null
    }

    override fun close() {
        closeSession()
        input.close()
    }

    companion object : ServiceKey<DeviceManager>(::DeviceManager) {
        private const val LAST_DEVICE_KEY = "dockside.lastDevice"
        /** With the status's other checks, less than the 20 s dockside-mcp gives it. */
        private val CHECK_TIMEOUT = 8.seconds
    }
}

/**
 * The box frames are fitted into: the panel's, grown in both directions to [longSide] when that is
 * larger. Both, because the device's shape may differ from the panel's (a portrait phone in a wide
 * panel would otherwise be limited by the panel's height).
 */
internal fun viewportFor(panel: Pair<Int, Int>, longSide: Int): Pair<Int, Int> =
    maxOf(panel.first, longSide) to maxOf(panel.second, longSide)
