package dev.dockside.perf

import dev.dockside.cdp.StackFrame
import dev.dockside.core.host.Dockside
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLogger
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/** A function in a CPU profile: where it is (mapped to the source when Metro can) and its name. */
data class CpuFrame(val name: String, val file: String, val line: Int, val column: Int) {
    /** The engine's own entries: (root), (program), (idle), (garbage collector), Hermes' [root], [Native] …, [Host Function] …. */
    val synthetic: Boolean get() = file.isEmpty() && (name.startsWith("(") || name.startsWith("["))
    val isRoot: Boolean get() = file.isEmpty() && (name == "(root)" || name == "[root]")
    val ours: Boolean get() = file.startsWith("/") && "/node_modules/" !in file
    val library: String? get() = file.substringAfter("/node_modules/", "").takeIf { it.isNotEmpty() }?.let { rest ->
        if (rest.startsWith("@")) rest.split("/").take(2).joinToString("/") else rest.substringBefore("/")
    }
    val label: String get() = name.ifEmpty { "(anonymous)" }
    val where: String get() = if (file.isEmpty()) "" else "${file.substringAfterLast('/')}:$line"

    /** What the function is, for its colour: gc, engine, ours, react-native, react, library or other. */
    val kind: String get() = when {
        name == "(garbage collector)" -> "gc"
        synthetic -> "engine"
        ours -> "ours"
        library == "react-native" || library?.startsWith("@react-native") == true -> "react-native"
        library?.startsWith("react") == true || library == "scheduler" -> "react"
        library != null -> "library"
        else -> "other"
    }
}

/** One node of the call tree; calls of the same function from the same caller are merged. */
class CpuNode(val frame: CpuFrame, var selfMs: Double = 0.0, var totalMs: Double = 0.0) {
    val children = mutableListOf<CpuNode>()
}

/** A function's time across the profile: [selfMs] in its own code, [totalMs] including what it called. */
data class CpuFunction(val frame: CpuFrame, val selfMs: Double, val totalMs: Double)

/** A call on the JS thread from [startMs] to [endMs] (from the profile's start), [depth] calls deep. */
data class CpuSpan(val depth: Int, val startMs: Double, val endMs: Double, val frame: CpuFrame)

/**
 * A stretch of time the JS thread worked without a pause. [top] is the function that took most of
 * it (a native call counts for the JavaScript that made it); [ours] the project's own, when one took a real share.
 */
data class BusyStretch(val startMs: Double, val endMs: Double, val top: CpuFrame?, val ours: CpuFrame?) {
    val ms: Double get() = endMs - startMs
    val main: CpuFrame? get() = ours ?: top
}

class CpuProfile(
    val durationMs: Double,
    val root: CpuNode,
    val functions: List<CpuFunction>,
    val file: File?,
    /** The calls in time order (the flame chart), and the stretches of uninterrupted work. */
    val spans: List<CpuSpan> = emptyList(),
    val busy: List<BusyStretch> = emptyList(),
) {
    /** When the profile started (wall clock, ms), to place it on the timeline; null for a file opened later. */
    @Volatile var wallStart: Long? = null

    /** Time the JS thread was busy: not idle (V8's (idle), Hermes' samples on [root] itself). */
    val busyMs: Double get() = root.totalMs - root.selfMs - (root.children.firstOrNull { it.frame.name == "(idle)" }?.totalMs ?: 0.0)

    companion object {
        /**
         * Reads a profile in the DevTools format (`Profiler.stop`'s `profile`): nodes with parent →
         * child links, and the samples with the time since the previous one. [map] gives the frame to
         * show for a raw frame (the source location).
         */
        fun parse(profile: JsonObject, file: File?, map: (CpuFrame) -> CpuFrame = { it }): CpuProfile {
            data class Raw(val id: Int, val frame: CpuFrame, val children: List<Int>, val hits: Int)
            val parsed = (profile["nodes"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val call = o["callFrame"] as? JsonObject ?: return@mapNotNull null
                Raw(
                    id = o.int("id") ?: return@mapNotNull null,
                    frame = map(CpuFrame(call.str("functionName"), call.str("url").takeUnless { it.startsWith("[") }.orEmpty(), (call.int("lineNumber") ?: -1) + 1, call.int("columnNumber") ?: 0)),
                    children = (o["children"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull },
                    hits = o.int("hitCount") ?: 0,
                )
            }.associateBy { it.id }
            // Hermes gives the line that was running, not the function's: a named function is one frame, at the first
            // line sampled (anonymous ones keep their line, or every callback of a file would be one).
            val first = HashMap<Pair<String, String>, CpuFrame>()
            parsed.values.forEach { r ->
                val f = r.frame
                if (f.name.isNotEmpty() && !f.synthetic) first.merge(f.name to f.file, f) { a, b -> if (b.line < a.line || b.line == a.line && b.column < a.column) b else a }
            }
            val nodes = parsed.mapValues { (_, r) -> first[r.frame.name to r.frame.file]?.let { r.copy(frame = it) } ?: r }
            // Self time of each node: the time of its samples (each sample lasts until the next one).
            val self = HashMap<Int, Double>()
            val samples = (profile["samples"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            val deltas = (profile["timeDeltas"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.doubleOrNull ?: 0.0 }
            val start = profile.long("startTime")
            val end = profile.long("endTime")
            // Hermes starts at 0 and its first gap spans the app's whole life: a gap longer than
            // MAX_GAP_MICROS is not time the profile measured.
            val gaps = deltas.map { if (it < 0 || it > MAX_GAP_MICROS) 0.0 else it }
            val measured = gaps.sum()
            val typical = gaps.drop(1).filter { it > 0 }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
            val durationMs = if (start != null && end != null && start > 0 && end > start && end - start <= measured + MAX_GAP_MICROS) (end - start) / 1000.0
                else (measured + typical) / 1000.0
            if (samples.isNotEmpty() && gaps.size == samples.size) {
                for (i in samples.indices) {
                    // A sample lasts until the next one; the last one as long as a typical one.
                    val lasting = if (i + 1 < gaps.size) gaps[i + 1] else typical
                    self.merge(samples[i], lasting / 1000.0, Double::plus)
                }
            } else {
                val hits = nodes.values.sumOf { it.hits }.coerceAtLeast(1)
                nodes.values.forEach { self[it.id] = durationMs * it.hits / hits }
            }
            val childIds = nodes.values.flatMap { it.children }.toSet()
            val rootRaw = nodes.values.firstOrNull { it.id !in childIds }
            val root = CpuNode(CpuFrame("(root)", "", 0, 0))
            val functions = HashMap<CpuFrame, DoubleArray>()
            // Merges each raw node into [into]; returns its total time. [onStack] keeps recursion from counting twice.
            fun walk(raw: Raw, into: CpuNode, onStack: MutableMap<CpuFrame, Int>, depth: Int): Double {
                val own = self[raw.id] ?: 0.0
                into.selfMs += own
                val f = functions.getOrPut(raw.frame) { DoubleArray(2) }
                f[0] += own
                onStack.merge(raw.frame, 1, Int::plus)
                var total = own
                if (depth < 400) for (id in raw.children) {
                    val child = nodes[id] ?: continue
                    val node = into.children.firstOrNull { it.frame == child.frame } ?: CpuNode(child.frame).also { into.children += it }
                    total += walk(child, node, onStack, depth + 1)
                }
                if (onStack.merge(raw.frame, -1, Int::plus) == 0) {
                    onStack.remove(raw.frame)
                    f[1] += total
                }
                return total
            }
            if (rootRaw != null) {
                if (rootRaw.frame.isRoot) {
                    for (id in rootRaw.children) {
                        val child = nodes[id] ?: continue
                        val node = root.children.firstOrNull { it.frame == child.frame } ?: CpuNode(child.frame).also { root.children += it }
                        walk(child, node, HashMap(), 1)
                    }
                    root.selfMs = self[rootRaw.id] ?: 0.0
                } else {
                    val node = CpuNode(rootRaw.frame).also { root.children += it }
                    walk(rootRaw, node, HashMap(), 1)
                }
            }
            fun totals(n: CpuNode): Double {
                n.totalMs = n.selfMs + n.children.sumOf { totals(it) }
                n.children.sortByDescending { it.totalMs }
                return n.totalMs
            }
            totals(root)
            val list = functions.map { (frame, t) -> CpuFunction(frame, t[0], t[1]) }
                .filter { !it.frame.isRoot }
                .sortedByDescending { it.selfMs }
            val (spans, busy) = if (samples.isNotEmpty() && gaps.size == samples.size) {
                val parent = HashMap<Int, Int>()
                nodes.values.forEach { n -> n.children.forEach { parent[it] = n.id } }
                val stacks = HashMap<Int, List<CpuFrame>>()
                fun stack(id: Int): List<CpuFrame> = stacks.getOrPut(id) {
                    val out = ArrayList<CpuFrame>()
                    var at: Int? = id
                    var guard = 0
                    while (at != null && guard++ < 1000) {
                        val n = nodes[at] ?: break
                        if (!n.frame.isRoot) out += n.frame
                        at = parent[at]
                    }
                    out.reversed()
                }
                var t = 0.0
                val timed = samples.indices.map { i ->
                    val lasting = (if (i + 1 < gaps.size) gaps[i + 1] else typical) / 1000.0
                    Triple(t, lasting, stack(samples[i])).also { t += lasting }
                }
                timeline(timed) to busyStretches(timed)
            } else emptyList<CpuSpan>() to emptyList()
            return CpuProfile(durationMs, root, list, file, spans, busy)
        }

        private fun idle(stack: List<CpuFrame>) = stack.isEmpty() || stack.first().let { it.synthetic && (it.name == "(idle)" || it.name == "(program)") }

        /** Samples (start, duration, stack) as spans: a call lasts while its frame stays at its depth. */
        internal fun timeline(samples: List<Triple<Double, Double, List<CpuFrame>>>): List<CpuSpan> {
            val out = ArrayList<CpuSpan>()
            val open = ArrayList<Pair<CpuFrame, Double>>()
            var end = 0.0
            fun closeFrom(depth: Int, at: Double) {
                while (open.size > depth) {
                    val (frame, start) = open.removeAt(open.size - 1)
                    if (at > start) out += CpuSpan(open.size, start, at, frame)
                }
            }
            for ((start, lasting, full) in samples) {
                if (lasting <= 0) continue
                val stack = if (idle(full)) emptyList() else full.take(MAX_DEPTH)
                var same = 0
                while (same < open.size && same < stack.size && open[same].first == stack[same]) same++
                closeFrom(same, start)
                for (d in same until stack.size) open += stack[d] to start
                end = start + lasting
            }
            closeFrom(0, end)
            return out.sortedWith(compareBy({ it.startMs }, { it.depth }))
        }

        /** The stretches of at least [MIN_BUSY_MS] where the thread worked; pauses shorter than [MAX_PAUSE_MS] do not end one. */
        internal fun busyStretches(samples: List<Triple<Double, Double, List<CpuFrame>>>): List<BusyStretch> {
            val out = ArrayList<BusyStretch>()
            var start = -1.0
            var end = 0.0
            var pause = 0.0
            val all = HashMap<CpuFrame, Double>()
            val own = HashMap<CpuFrame, Double>()
            fun close() {
                if (start >= 0 && end - start >= MIN_BUSY_MS) {
                    val top = all.maxByOrNull { it.value }
                    val ours = own.maxByOrNull { it.value }?.takeIf { it.value >= (end - start) * 0.2 }
                    out += BusyStretch(start, end, top?.key, ours?.key)
                }
                start = -1.0
                all.clear()
                own.clear()
            }
            for ((at, lasting, stack) in samples) {
                if (lasting <= 0) continue
                if (idle(stack)) {
                    pause += lasting
                    if (pause > MAX_PAUSE_MS) close()
                    continue
                }
                pause = 0.0
                if (start < 0) start = at
                end = at + lasting
                // The engine's own work counts for the JavaScript that asked for it.
                stack.lastOrNull { !it.synthetic }?.let { all.merge(it, lasting, Double::plus) }
                stack.lastOrNull { it.ours }?.let { own.merge(it, lasting, Double::plus) }
            }
            close()
            return out
        }

        private const val MAX_DEPTH = 120
        private const val MIN_BUSY_MS = 16.0
        private const val MAX_PAUSE_MS = 4.0

        private const val MAX_GAP_MICROS = 10_000_000.0

        private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this?.toList() ?: emptyList()
        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.content.orEmpty()
        private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
    }
}

/**
 * Hermes' sampling CPU profiler, through the app's DevTools connection: where the JavaScript thread
 * spends its time, as a call tree (flame graph) and per function, mapped to the source through Metro.
 * Each profile is also saved as a `.cpuprofile` file, which Chrome DevTools and speedscope open.
 */
class CpuProfiler(private val ctx: DocksideContext) {
    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _profile = MutableStateFlow<CpuProfile?>(null)
    val profile: StateFlow<CpuProfile?> = _profile.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Volatile private var startedAt = 0L

    /** Starts sampling; false (with [error] set) when the app can't be profiled. */
    suspend fun start(): Boolean {
        val client = RuntimeBridge.getInstance(ctx).client
        if (client == null) {
            _error.value = "The app is not connected. Run it first."
            return false
        }
        return try {
            // Hermes has no Profiler.enable (V8 needs it).
            runCatching { client.send("Profiler.enable") }
            // Finer than Hermes' default where it is supported; ignored otherwise.
            runCatching { client.send("Profiler.setSamplingInterval", buildJsonObject { put("interval", SAMPLING_MICROS) }) }
            client.send("Profiler.start")
            startedAt = System.currentTimeMillis()
            _recording.value = true
            _error.value = null
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            LOG.info("Could not start the CPU profiler", e)
            _error.value = "The app's JavaScript engine did not start profiling (${e.message}). Profiling needs Hermes."
            false
        }
    }

    /** Stops sampling and reads the profile. */
    suspend fun stop(): CpuProfile? {
        val client = RuntimeBridge.getInstance(ctx).client
        _recording.value = false
        if (client == null) {
            _error.value = "The app disconnected while profiling."
            return null
        }
        val raw = try {
            client.send("Profiler.stop", timeoutSeconds = 120)["profile"] as? JsonObject
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            LOG.info("Could not stop the CPU profiler", e)
            _error.value = "The app did not return the profile (${e.message})."
            return null
        } ?: run {
            _error.value = "The app returned no profile."
            return null
        }
        val scripts = runCatching { dev.dockside.cdp.Scripts.list(client) }.getOrDefault(emptyMap())
        val profile = withContext(Dispatchers.Default) { analyze(raw, scripts) }
        profile.wallStart = startedAt
        _profile.value = profile
        return profile
    }

    /** Profiles for [millis] and returns the result. */
    suspend fun profileFor(millis: Long): CpuProfile? {
        if (!start()) return null
        kotlinx.coroutines.delay(millis)
        return stop()
    }

    /** Opens a `.cpuprofile` file (one saved earlier, or from Chrome DevTools). */
    suspend fun load(file: File): CpuProfile? = withContext(Dispatchers.IO) {
        val raw = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull()
        if (raw == null) {
            _error.value = "${file.name} is not a CPU profile."
            return@withContext null
        }
        analyze(raw, emptyMap(), save = false, file = file).also {
            _profile.value = it
            _error.value = null
        }
    }

    private suspend fun analyze(raw: JsonObject, scripts: Map<Int, String>, save: Boolean = true, file: File? = null): CpuProfile {
        val saved = file ?: if (save) save(raw) else null
        // Frames with a script id but no URL get the script's URL; then each distinct one is mapped once.
        val frames = HashSet<StackFrame>()
        (raw["nodes"] as? JsonArray)?.forEach { node ->
            val call = (node as? JsonObject)?.get("callFrame") as? JsonObject ?: return@forEach
            val url = urlOf(call, scripts) ?: return@forEach
            frames += StackFrame(
                (call["functionName"] as? JsonPrimitive)?.content.orEmpty(), url,
                ((call["lineNumber"] as? JsonPrimitive)?.intOrNull ?: 0) + 1, (call["columnNumber"] as? JsonPrimitive)?.intOrNull ?: 0,
            )
        }
        val mapped = HashMap<StackFrame, StackFrame>()
        val symbolicator = RuntimeBridge.getInstance(ctx).symbolicator
        if (symbolicator != null) {
            // Metro answers a position it can't map with the bundle itself and no line.
            fun valid(f: StackFrame) = f.line > 0 && !f.file.startsWith("http")
            suspend fun map(frames: List<StackFrame>, shift: Int) = frames.chunked(400).forEach { chunk ->
                val asked = chunk.map { it.copy(column = it.column + shift) }
                runCatching { symbolicator.symbolicate(asked) }.getOrNull()?.let { out -> chunk.zip(out).forEach { (a, b) -> if (valid(b)) mapped[a] = b } }
            }
            val wanted = frames.toList().take(MAX_MAPPED)
            map(wanted, 0)
            // Hermes places a function's own frame on its first character, one column before what the source map has.
            map(wanted.filter { it !in mapped }, 1)
        }
        val withUrls = if (scripts.isEmpty()) raw else fillUrls(raw, scripts)
        return CpuProfile.parse(withUrls, saved) { f ->
            val m = mapped[StackFrame(f.name, f.file, f.line, f.column)] ?: return@parse f
            // Hermes' name is often empty for arrow functions; Metro's mapped one is the original.
            CpuFrame(f.name.ifEmpty { m.functionName }, m.file, m.line, m.column)
        }
    }

    private fun urlOf(call: JsonObject, scripts: Map<Int, String>): String? =
        (call["url"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
            ?: (call["scriptId"] as? JsonPrimitive)?.content?.toIntOrNull()?.let(scripts::get)

    private fun fillUrls(raw: JsonObject, scripts: Map<Int, String>): JsonObject {
        val nodes = (raw["nodes"] as? JsonArray) ?: return raw
        val filled = JsonArray(nodes.map { node ->
            val o = node as? JsonObject ?: return@map node
            val call = o["callFrame"] as? JsonObject ?: return@map node
            if ((call["url"] as? JsonPrimitive)?.content?.isNotEmpty() == true) return@map node
            val url = urlOf(call, scripts) ?: return@map node
            JsonObject(o + ("callFrame" to JsonObject(call + ("url" to JsonPrimitive(url)))))
        })
        return JsonObject(raw + ("nodes" to filled))
    }

    private fun save(raw: JsonObject): File? = runCatching {
        val dir = File(Dockside.host.systemDir, "dockside/cpu-profiles/${ctx.key}").apply { mkdirs() }
        prune(dir, KEPT - 1)
        File(dir, "Profile ${SimpleDateFormat("yyyy-MM-dd HH.mm.ss").format(Date())}.cpuprofile").apply { writeText(raw.toString()) }
    }.onFailure { LOG.info("Could not save the CPU profile", it) }.getOrNull()

    companion object : ServiceKey<CpuProfiler>(::CpuProfiler) {
        private val LOG = docksideLogger<CpuProfiler>()
        private const val SAMPLING_MICROS = 1000
        private const val MAX_MAPPED = 8000
        private const val KEPT = 20

        /** Deletes all but the [kept] newest `.cpuprofile` files in [dir], before a new one is saved there. */
        internal fun prune(dir: File, kept: Int) {
            dir.listFiles { f -> f.extension == "cpuprofile" }?.sortedByDescending { it.lastModified() }?.drop(kept)?.forEach { it.delete() }
        }

        /** The profile as text for an agent: the busiest functions, by self and by total time, and the hottest paths. */
        fun describe(profile: CpuProfile, limit: Int = 25): String = buildString {
            fun ms(v: Double) = "%.1f ms".format(java.util.Locale.ROOT, v)
            fun pct(v: Double) = "%.0f%%".format(java.util.Locale.ROOT, if (profile.root.totalMs > 0) v * 100 / profile.root.totalMs else 0.0)
            append("Profiled ${ms(profile.durationMs)}; JS thread busy ${ms(profile.busyMs)} (${pct(profile.busyMs)}).\n")
            profile.file?.let { append("Saved as ${it.path} (opens in Chrome DevTools or speedscope).\n") }
            val real = profile.functions.filter { it.frame.name != "(idle)" }
            append("\nBy self time (time in the function's own code):\n")
            real.take(limit).forEach { f -> append("  ${ms(f.selfMs)}\t${pct(f.selfMs)}\t${f.frame.label}\t${location(f.frame)}\n") }
            append("\nBy total time (including what it called):\n")
            real.filter { !it.frame.synthetic }.sortedByDescending { it.totalMs }.take(limit).forEach { f ->
                append("  ${ms(f.totalMs)}\t${pct(f.totalMs)}\t${f.frame.label}\t${location(f.frame)}\n")
            }
            val ours = real.filter { it.frame.ours }.sortedByDescending { it.totalMs }.take(limit)
            if (ours.isNotEmpty()) {
                append("\nYour code by total time:\n")
                ours.forEach { f -> append("  ${ms(f.totalMs)}\t${pct(f.totalMs)}\tself ${ms(f.selfMs)}\t${f.frame.label}\t${location(f.frame)}\n") }
            }
            append("\nTime by package (the engine's own work counts for the code that called it):\n")
            byPackage(profile.root).entries.sortedByDescending { it.value }.take(12).forEach { (name, v) -> append("  ${ms(v)}\t${pct(v)}\t$name\n") }
            append("\nHottest paths:\n")
            hottest(profile.root, 5).forEach { path -> append("  ${path.joinToString(" → ") { it.frame.label }}  (${ms(path.last().totalMs)})\n") }
        }.trimEnd()

        /** Self time per package; a native or host function's time goes to the package of the JavaScript that called it. */
        fun byPackage(root: CpuNode): Map<String, Double> {
            val out = HashMap<String, Double>()
            fun owner(f: CpuFrame): String? = when {
                f.synthetic -> null
                f.ours -> "(your code)"
                else -> f.library ?: "(other)"
            }
            fun walk(n: CpuNode, inherited: String?, depth: Int) {
                val own = owner(n.frame) ?: inherited
                if (n.selfMs > 0 && !n.frame.isRoot && n.frame.name != "(idle)") out.merge(own ?: n.frame.name, n.selfMs, Double::plus)
                if (depth < 400) n.children.forEach { walk(it, own, depth + 1) }
            }
            walk(root, null, 0)
            return out
        }

        private fun location(f: CpuFrame) = when {
            f.file.isEmpty() -> ""
            f.file.startsWith("http") -> "(bundle) line ${f.line}"
            else -> "${f.file}:${f.line}"
        }

        /** The [count] heaviest call paths, each followed from the top while one child holds most of the time. */
        fun hottest(root: CpuNode, count: Int): List<List<CpuNode>> =
            root.children.filter { it.frame.name != "(idle)" }.take(count).map { start ->
                val path = mutableListOf(start)
                var node = start
                while (true) {
                    val next = node.children.firstOrNull() ?: break
                    if (next.totalMs < node.totalMs * 0.5 || path.size > 30) break
                    path += next
                    node = next
                }
                path
            }
    }
}
