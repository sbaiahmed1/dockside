package dev.dockside.perf

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.DeviceManager
import dev.dockside.project.AppRunner
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * Startup time of each launch Dockside makes: from the launch command to React Native starting (native
 * app start), to the bundle starting (runtime set up, bundle loaded), to React Native's "startup
 * finished" mark (the app's code run up to its first screen). Kept per project, to spot regressions.
 */
class StartupService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    @Serializable
    data class Run(
        val time: Long,
        val device: String,
        /** Launch command → React Native starts (ms; null when Dockside did not launch the app). */
        val nativeMs: Long?,
        /** React Native starts → the bundle starts running. */
        val bundleMs: Long?,
        /** The bundle starts → React Native's startup is finished (first screen). */
        val screenMs: Long?,
    ) {
        val totalMs: Long? get() = if (nativeMs != null && bundleMs != null && screenMs != null) nativeMs + bundleMs + screenMs else null
        /** From React Native's start: comparable even without Dockside's launch time. */
        val appMs: Long? get() = if (bundleMs != null && screenMs != null) bundleMs + screenMs else null
    }

    private val _runs = MutableStateFlow(load())

    /** Measured launches, newest last. */
    val runs: StateFlow<List<Run>> = _runs.asStateFlow()

    private var measuredLaunch = 0L

    init {
        RuntimeBridge.getInstance(ctx).onConnect { measureAfterLaunch() }
    }

    /** After Dockside launched the app and it connected: reads its startup marks. */
    suspend fun measureAfterLaunch(): Run? {
        val launchedAt = AppRunner.getInstance(ctx).launchedAt
        if (launchedAt == 0L || launchedAt == measuredLaunch) return null
        val bridge = RuntimeBridge.getInstance(ctx)
        val raw = withTimeoutOrNull(60_000) {
            var timing: JsonObject? = null
            while (timing == null) {
                timing = runCatching { bridge.call("startupTiming") }.getOrNull() as? JsonObject
                if (timing == null) delay(500)
            }
            timing
        } ?: return null
        val run = fromTiming(raw, launchedAt, DeviceManager.getInstance(ctx).selected.value?.name ?: "Device") ?: return null
        measuredLaunch = launchedAt
        record(run)
        return run
    }

    /** Adds a measured launch to the history (the last [MAX]), saved in the project's store. */
    internal fun record(run: Run) {
        _runs.value = (_runs.value + run).takeLast(MAX)
        save(_runs.value)
    }

    private fun load(): List<Run> = runCatching {
        ctx.kv.get(KEY)?.let { json.decodeFromString<List<Run>>(it) }
    }.getOrNull().orEmpty()

    private fun save(runs: List<Run>) = ctx.kv.set(KEY, json.encodeToString(runs))

    companion object : ServiceKey<StartupService>(::StartupService) {
        private const val KEY = "dockside.startup.history"
        private const val MAX = 50
        private val json = Json { ignoreUnknownKeys = true }

        /** A run from the app's startup marks ([raw]: performance.now() clock, with "now" and "date" taken together). */
        fun fromTiming(raw: JsonObject, launchedAt: Long, device: String): Run? {
            fun n(k: String) = (raw[k] as? JsonPrimitive)?.doubleOrNull
            val now = n("now") ?: return null
            val date = n("date") ?: return null
            val start = n("startTime") ?: return null
            val end = n("endTime")
            val bundle = n("bundleStart")
            // Marks as wall-clock times.
            fun wall(mark: Double) = date - (now - mark)
            val native = (wall(start) - launchedAt).toLong().takeIf { it in 0..120_000 }
            return Run(
                time = launchedAt,
                device = device,
                nativeMs = native,
                bundleMs = bundle?.let { (it - start).toLong().coerceAtLeast(0) },
                screenMs = if (bundle != null && end != null) (end - bundle).toLong().coerceAtLeast(0) else null,
            )
        }

        /**
         * How [run] compares with the median of up to five earlier runs on the same device: the ratio
         * (1.25 = 25% slower), or null without earlier runs.
         */
        fun comparedWithBefore(run: Run, earlier: List<Run>): Double? {
            val previous = earlier.filter { it.device == run.device && it.time < run.time && it.appMs != null }.takeLast(5).mapNotNull { it.appMs }.sorted()
            val current = run.appMs ?: return null
            if (previous.isEmpty()) return null
            val median = previous[previous.size / 2].coerceAtLeast(1)
            return current.toDouble() / median
        }
    }
}
