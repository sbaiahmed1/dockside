package dev.dockside.perf

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.android.Adb
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.util.Cli
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

/** One point of the performance graphs (null: not measured on this platform or in this window). */
data class PerfPoint(
    val time: Long,
    val jsFps: Int?,
    /** Share of the time the JS thread was blocked (0..1). */
    val jsLoad: Double?,
    val heapMb: Double?,
    /** The longest time between two JS frames in the window (ms). */
    val longestFrameMs: Double? = null,
    /** Frames the UI thread drew per second (Android: gfxinfo) and the janky share of them. */
    val uiFps: Double? = null,
    val jank: Double? = null,
    /** The app process's CPU use (% of one core) and memory (MB). */
    val cpu: Double? = null,
    val memoryMb: Double? = null,
)

/** A commit that took longer than a frame, with the components that took the time. */
data class SlowCommit(val time: Long, val ms: Double, val components: List<Component>) {
    data class Component(val id: Int, val name: String, val ms: Double, val site: JsonObject?)
}

/**
 * The performance monitor: samples from the app's JS thread (frame rate, load, heap, commits) through
 * the injected runtime, and from the device (process CPU and memory; on Android the UI thread's frames).
 */
class PerformanceService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    private val _points = MutableStateFlow<List<PerfPoint>>(emptyList())
    val points: StateFlow<List<PerfPoint>> = _points.asStateFlow()

    private val _slow = MutableStateFlow<List<SlowCommit>>(emptyList())
    val slow: StateFlow<List<SlowCommit>> = _slow.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        _running.value = true
        job = scope.launch { loop() }
    }

    fun stop() {
        job?.cancel()
        job = null
        _running.value = false
        scope.launch { runCatching { RuntimeBridge.getInstance(ctx).call("perfStop") } }
    }

    private val _profiling = MutableStateFlow(false)
    val profiling: StateFlow<Boolean> = _profiling.asStateFlow()

    private val _profile = MutableStateFlow<RenderProfile?>(null)

    /** The last render profile (Profile Renders → Stop). */
    val profile: StateFlow<RenderProfile?> = _profile.asStateFlow()

    /** Starts recording every render, with why it happened. */
    suspend fun startProfile(): Boolean {
        val ok = runCatching { RuntimeBridge.getInstance(ctx).call("profileStart") }.getOrNull() != null
        _profiling.value = ok
        return ok
    }

    suspend fun stopProfile(): RenderProfile? {
        _profiling.value = false
        val raw = runCatching { RuntimeBridge.getInstance(ctx).call("profileStop") }.getOrNull() as? JsonObject ?: return null
        return parseProfile(raw, System.currentTimeMillis()).also { _profile.value = it }
    }

    /** What grew between two heap snapshots: a group, how many new objects survive, and what holds one. */
    data class Growth(val group: String, val count: Int, val bytes: Long, val path: List<String>?, val site: dev.dockside.cdp.StackFrame? = null)

    /** Script ids of the last snapshot's session, to their URLs (from Debugger.scriptParsed). */
    private val scripts = java.util.concurrent.ConcurrentHashMap<Int, String>()

    private var baselineHeap: HeapSnapshot? = null

    /** Whether a baseline was taken, for `heapCompare` to compare with. */
    val hasBaseline: Boolean get() = baselineHeap != null
    var lastHeapSummary: String? = null

    private val _growth = MutableStateFlow<List<Growth>?>(null)

    /** The last comparison of two heap snapshots (null before one was made). */
    val growth: StateFlow<List<Growth>?> = _growth.asStateFlow()

    /** Collects garbage, then takes a Hermes heap snapshot through the app's debugger connection. */
    suspend fun takeHeapSnapshot(): HeapSnapshot? {
        val client = RuntimeBridge.getInstance(ctx).client ?: return null
        val json = StringBuilder()
        return kotlinx.coroutines.coroutineScope {
            val collecting = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                client.events.collect { e ->
                    if (e.method == "HeapProfiler.addHeapSnapshotChunk") json.append((e.params["chunk"] as? JsonPrimitive)?.content.orEmpty())
                    if (e.method == "Debugger.scriptParsed") {
                        val id = (e.params["scriptId"] as? JsonPrimitive)?.content?.toIntOrNull()
                        val url = (e.params["url"] as? JsonPrimitive)?.content
                        if (id != null && !url.isNullOrEmpty()) scripts[id] = url
                    }
                }
            }
            try {
                // Lists the loaded scripts (scriptParsed), to place closures in the code.
                if (scripts.isEmpty()) scripts.putAll(dev.dockside.cdp.Scripts.list(client))
                runCatching { client.send("HeapProfiler.enable") }
                runCatching { client.send("HeapProfiler.collectGarbage", timeoutSeconds = 60) }
                client.send("HeapProfiler.takeHeapSnapshot", buildJsonObject { put("reportProgress", false) }, timeoutSeconds = 180)
                delay(300)
            } finally {
                collecting.cancel()
            }
            // Parsed from the collected text itself: a copy into a String doubled the peak (a snapshot is often 100 MB+).
            if (json.isEmpty()) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { HeapSnapshot.parse(json) }
        }
    }

    /** The first snapshot: what later ones are compared with. */
    suspend fun heapBaseline(): Boolean {
        baselineHeap = takeHeapSnapshot()
        _growth.value = null
        return baselineHeap != null
    }

    /** A second snapshot compared with the baseline: the objects that are new and still alive, by kind. */
    suspend fun heapCompare(limit: Int = 30): List<Growth>? {
        val before = baselineHeap ?: return null
        val after = takeHeapSnapshot() ?: return null
        lastHeapSummary = after.metaSummary
        // The debugger does not replay its scripts when another session holds it (js-debug in VS Code): the closures
        // are then placed in the app's bundle, the one script React Native runs.
        val bundle = if (after.locations.values.any { (script, _, _) -> !scripts.containsKey(script) }) {
            RuntimeBridge.getInstance(ctx).client?.let { runCatching { dev.dockside.cdp.Scripts.bundleUrl(it) }.getOrNull() }
        } else null
        val groups = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            after.newSince(before).filter { !it.name.startsWith("(") }.take(limit).mapIndexed { i, g ->
                // What holds the largest groups (finding the path is the costly part).
                val path = if (i < 8) after.retainerNodes(g.sample) else null
                // The function closest to the objects that keeps them: where it is defined.
                val closure = path?.asReversed()?.firstNotNullOfOrNull { (n, _) -> if (after.isClosure(n)) after.locations[n] else null }
                val frame = closure?.let { (script, line, column) -> (scripts[script] ?: bundle)?.let { dev.dockside.cdp.StackFrame("<closure>", it, line + 1, column) } }
                Growth(g.name, g.count, g.bytes, path?.map { it.second }, frame)
            }
        }.map { g ->
            val frame = g.site ?: return@map g
            val mapped = RuntimeBridge.getInstance(ctx).symbolicator?.let { runCatching { it.symbolicate(listOf(frame)).first() }.getOrNull() }
            g.copy(site = mapped ?: frame)
        }
        _growth.value = groups
        return groups
    }

    fun clear() {
        _points.value = emptyList()
        _slow.value = emptyList()
    }

    private suspend fun loop() {
        val bridge = RuntimeBridge.getInstance(ctx)
        var since = 0L
        var started = false
        val device = DeviceManager.getInstance(ctx)
        var process: ProcessSampler? = null
        while (kotlin.coroutines.coroutineContext.isActive) {
            if (!started) started = runCatching { bridge.call("perfStart") }.getOrNull() != null
            val raw = if (started) runCatching { bridge.call("perfSamples", buildJsonObject { put("since", since) }) }.getOrNull() as? JsonObject else null
            if (raw == null) started = false
            val selected = device.selected.value
            val appId = (AppRunner.getInstance(ctx).state.value as? RunState.Launched)?.appId
            if (selected != null && appId != null && process?.matches(selected, appId) != true) process = ProcessSampler(selected, appId, device)
            val native = process?.let { runCatching { it.sample() }.getOrNull() }
            if (raw != null) {
                since = (raw["now"] as? JsonPrimitive)?.longOrNull ?: since
                val samples = (raw["samples"] as? JsonArray).orEmpty().map { it.jsonObject }
                val points = samples.mapIndexed { i, s ->
                    PerfPoint(
                        time = s.long("t") ?: System.currentTimeMillis(),
                        jsFps = s.num("jsFps")?.toInt(),
                        jsLoad = s.num("jsLoad"),
                        heapMb = s.num("heap")?.let { it / 1_048_576 },
                        longestFrameMs = s.num("longestFrame"),
                    ).let { p -> if (i == samples.lastIndex && native != null) p.copy(uiFps = native.uiFps, jank = native.jank, cpu = native.cpu, memoryMb = native.memoryMb) else p }
                }
                if (points.isNotEmpty()) _points.value = (_points.value + points).takeLast(MAX_POINTS)
                val slow = parseSlow(raw["slow"] as? JsonArray)
                if (slow.isNotEmpty()) _slow.value = (_slow.value + slow).takeLast(200)
            } else if (native != null) {
                _points.value = (_points.value + nativePoint(System.currentTimeMillis(), native)).takeLast(MAX_POINTS)
            }
            delay(1000)
        }
    }

    companion object : ServiceKey<PerformanceService>(::PerformanceService) {
        const val MAX_POINTS = 600

        /** A point with only what the device measured (the app's runtime did not answer). */
        fun nativePoint(time: Long, native: NativeSample) =
            PerfPoint(time, jsFps = null, jsLoad = null, heapMb = null, uiFps = native.uiFps, jank = native.jank, cpu = native.cpu, memoryMb = native.memoryMb)

        fun parseProfile(raw: JsonObject, now: Long): RenderProfile {
            val commits = (raw["commits"] as? JsonArray).orEmpty()
            val started = raw.long("started") ?: now
            val components = (raw["components"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                ProfiledComponent(
                    o.num("id")?.toInt() ?: 0, o["name"]?.jsonPrimitive?.content ?: "Anonymous", o.num("renders")?.toInt() ?: 0,
                    o.num("totalMs") ?: 0.0, o.num("maxMs") ?: 0.0,
                    (o["reasons"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.intOrNull ?: 0 }.orEmpty(),
                    o["site"] as? JsonObject,
                )
            }
            return RenderProfile((now - started) / 1000.0, commits.size, components)
        }

        fun parseSlow(array: JsonArray?): List<SlowCommit> = array.orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            SlowCommit(
                time = o.long("t") ?: return@mapNotNull null,
                ms = o.num("ms") ?: return@mapNotNull null,
                components = (o["components"] as? JsonArray).orEmpty().mapNotNull { c ->
                    val co = c as? JsonObject ?: return@mapNotNull null
                    SlowCommit.Component(co.num("id")?.toInt() ?: 0, co["name"]?.jsonPrimitive?.content ?: "Anonymous", co.num("ms") ?: 0.0, co["site"] as? JsonObject)
                },
            )
        }

        private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this?.toList() ?: emptyList()
        private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull
        private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
    }
}

/** One component in a render profile: how often and how long it rendered, and why. */
data class ProfiledComponent(val id: Int, val name: String, val renders: Int, val totalMs: Double, val maxMs: Double, val reasons: Map<String, Int>, val site: JsonObject?)

data class RenderProfile(val seconds: Double, val commits: Int, val components: List<ProfiledComponent>)

/** What the device says about the app's process. */
data class NativeSample(val cpu: Double?, val memoryMb: Double?, val uiFps: Double?, val jank: Double?)

/**
 * Samples the app's process: on the iOS simulator it is a Mac process (ps); on Android, /proc through
 * adb, and the UI thread's frames from `dumpsys gfxinfo`.
 */
class ProcessSampler(private val device: DeviceDescriptor, private val appId: String, private val devices: DeviceManager) {
    private var lastCpu: Pair<Long, Long>? = null
    private var lastFrames: Triple<Long, Long, Long>? = null
    private var iosPath: String? = null

    fun matches(d: DeviceDescriptor, id: String) = d.id == device.id && id == appId

    suspend fun sample(): NativeSample? = when (device.platform) {
        DevicePlatform.IOS -> sampleIos()
        DevicePlatform.ANDROID -> devices.android.adbFor(device)?.let { sampleAndroid(it) }
    }

    private suspend fun sampleIos(): NativeSample? {
        val path = iosPath ?: Cli.run("xcrun", "simctl", "get_app_container", device.id, appId, timeout = 10.seconds).stdout.trim()
            .takeIf { it.endsWith(".app") }?.also { iosPath = it } ?: return null
        val line = Cli.run("ps", "-axo", "pid=,%cpu=,rss=,command=", timeout = 10.seconds).stdout.lineSequence()
            .firstOrNull { it.contains("$path/") } ?: return null
        val parts = line.trim().split(Regex("\\s+"), limit = 4)
        return NativeSample(parts.getOrNull(1)?.toDoubleOrNull(), parts.getOrNull(2)?.toDoubleOrNull()?.let { it / 1024 }, null, null)
    }

    private suspend fun sampleAndroid(adb: Adb): NativeSample? {
        val pid = adb.shell("pidof", appId).stdout.trim().split(" ").firstOrNull()?.toIntOrNull() ?: return null
        val out = adb.shell("cat /proc/$pid/stat; grep VmRSS /proc/$pid/status; cat /proc/uptime").stdout
        val now = System.nanoTime()
        val stat = out.lineSequence().firstOrNull { it.startsWith("$pid ") }
        // After the command name (which may hold spaces) come the fields; utime and stime are 14 and 15.
        val fields = stat?.substringAfterLast(')')?.trim()?.split(" ")
        val ticks = fields?.let { (it.getOrNull(11)?.toLongOrNull() ?: 0) + (it.getOrNull(12)?.toLongOrNull() ?: 0) }
        val cpu = if (ticks != null) {
            val previous = lastCpu
            lastCpu = ticks to now
            previous?.let { (t0, n0) -> (ticks - t0) / 100.0 / ((now - n0) / 1e9) * 100 }
        } else null
        val rss = Regex("""VmRSS:\s+(\d+)""").find(out)?.groupValues?.get(1)?.toDoubleOrNull()?.let { it / 1024 }
        val gfx = adb.shell("dumpsys", "gfxinfo", appId).stdout
        val total = Regex("""Total frames rendered: (\d+)""").find(gfx)?.groupValues?.get(1)?.toLongOrNull()
        val janky = Regex("""Janky frames: (\d+)""").find(gfx)?.groupValues?.get(1)?.toLongOrNull()
        var uiFps: Double? = null
        var jank: Double? = null
        if (total != null && janky != null) {
            val previous = lastFrames
            lastFrames = Triple(total, janky, now)
            if (previous != null && total >= previous.first) {
                val seconds = (now - previous.third) / 1e9
                val frames = total - previous.first
                uiFps = frames / seconds
                jank = if (frames > 0) (janky - previous.second).toDouble() / frames else 0.0
            }
        }
        return NativeSample(cpu, rss, uiFps, jank)
    }
}
