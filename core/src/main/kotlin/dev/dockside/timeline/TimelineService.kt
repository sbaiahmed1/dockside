package dev.dockside.timeline

import dev.dockside.cdp.StackFrame
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.crash.CrashService
import dev.dockside.device.KeyInput
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.logs.LogLevel
import dev.dockside.logs.LogService
import dev.dockside.network.NetworkService
import dev.dockside.perf.PerformanceService
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.recording.RecordingService
import dev.dockside.router.RouterService
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.state.StateService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/** Where an event is drawn: one row of the timeline each. */
enum class Lane(val label: String) {
    INPUT("Input"),
    ROUTE("Route"),
    APP("App"),
    LOG("Logs"),
    NETWORK("Network"),
    STATE("State"),
    JS("JS thread"),
    PERFORMANCE("Slow frames"),
    ERROR("Errors"),
}

/**
 * Something that happened in the app at [time] (wall clock, ms), lasting until [end] for requests.
 * [detail] is shown when the event is selected; [location] opens the code; [requestId] the request.
 */
data class TimelineEvent(
    val time: Long,
    val lane: Lane,
    val title: String,
    val detail: String? = null,
    val end: Long? = null,
    val warning: Boolean = false,
    val location: StackFrame? = null,
    val requestId: String? = null,
)

/** The replay's frames and every event of the same time, frozen at [capturedAt]. */
class TimelineCapture(
    val capturedAt: Long,
    val start: Long,
    val end: Long,
    val frames: List<RecordingService.ReplayFrame>,
    val events: List<TimelineEvent>,
    val app: String,
    val device: String,
    /** The CPU profile recorded during the capture, if one was: its calls are drawn under the lanes. */
    val cpu: dev.dockside.perf.CpuProfile? = null,
) {
    /** The same capture with each of its texts as [change] makes it. */
    fun withTexts(change: (String) -> String) = TimelineCapture(
        capturedAt, start, end, frames,
        events.map { e -> e.copy(title = change(e.title), detail = e.detail?.let(change), location = e.location?.let { it.copy(functionName = change(it.functionName), file = change(it.file)) }) },
        change(app), change(device), cpu,
    )
}

/**
 * One time axis for what Dockside sees of the app: touches and keys, route changes, launches and
 * reloads, logs, requests, state actions, slow frames and errors, under the instant replay's frames.
 * Logs, requests, state and slow commits are kept by their own services; input, routes and the app's
 * lifecycle are recorded here as they happen.
 */
class TimelineService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    private val recorded = ArrayDeque<TimelineEvent>()
    private var down: Pair<TouchEvent, Long>? = null

    private val _capture = MutableStateFlow<TimelineCapture?>(null)
    /** The last capture, shown in the Timeline tab. */
    val capture: StateFlow<TimelineCapture?> = _capture.asStateFlow()

    init {
        scope.launch {
            RouterService.getInstance(ctx).current.collect { route ->
                if (route != null) record(TimelineEvent(System.currentTimeMillis(), Lane.ROUTE, route.display))
            }
        }
        scope.launch {
            var previous: BridgeState? = null
            RuntimeBridge.getInstance(ctx).state.collect { state ->
                val now = System.currentTimeMillis()
                when {
                    state is BridgeState.Connected && previous !is BridgeState.Connected -> record(TimelineEvent(now, Lane.APP, "JavaScript started", state.target.title))
                    state is BridgeState.Disconnected && previous is BridgeState.Connected -> record(TimelineEvent(now, Lane.APP, "JavaScript stopped", "The app reloaded, went away or crashed.", warning = true))
                }
                previous = state
            }
        }
        scope.launch {
            AppRunner.getInstance(ctx).state.collect { state ->
                val now = System.currentTimeMillis()
                when (state) {
                    is RunState.Working -> record(TimelineEvent(now, Lane.APP, state.step))
                    is RunState.Launched -> record(TimelineEvent(now, Lane.APP, "Launched ${state.appId ?: "the app"}", state.device.label))
                    is RunState.Failed -> record(TimelineEvent(now, Lane.APP, "Run failed", state.message, warning = true))
                    RunState.Idle -> {}
                }
            }
        }
    }

    private fun record(event: TimelineEvent) = synchronized(recorded) {
        recorded.addLast(event)
        while (recorded.size > MAX_RECORDED) recorded.removeFirst()
    }

    /** A touch on the device, from the device panel or an agent: taps and swipes are recorded when they end. */
    fun onTouch(event: TouchEvent, source: String = "") {
        val point = event.points.firstOrNull() ?: return
        val now = System.currentTimeMillis()
        when (event.phase) {
            TouchPhase.DOWN -> down = event to now
            TouchPhase.MOVE -> {}
            TouchPhase.UP -> {
                val (start, at) = down ?: return
                down = null
                val from = start.points.first()
                val moved = kotlin.math.hypot(point.x - from.x, point.y - from.y) > 0.04
                val where = "(%.2f, %.2f)".format(Locale.ROOT, from.x, from.y)
                val title = when {
                    start.points.size > 1 -> "Pinch"
                    moved -> "Swipe $where → (%.2f, %.2f)".format(Locale.ROOT, point.x, point.y)
                    // As React Native takes it.
                    now - at >= 500 -> "Long press $where"
                    else -> "Tap $where"
                }
                record(TimelineEvent(at, Lane.INPUT, title, source.ifEmpty { null }, end = now))
            }
        }
    }

    fun onKey(key: KeyInput, source: String = "") {
        val title = when (key) {
            is KeyInput.Text -> "Typed \"${key.text.take(40)}\""
            is KeyInput.Special -> "Key ${key.key.domKey}"
            else -> return
        }
        record(TimelineEvent(System.currentTimeMillis(), Lane.INPUT, title, source.ifEmpty { null }))
    }

    /** Something else done to the device or app (a button, a deep link, a setting). */
    fun note(lane: Lane, title: String, detail: String? = null) = record(TimelineEvent(System.currentTimeMillis(), lane, title, detail))

    /** Every event between [from] and [to], oldest first; long texts are cut, after [hide]. State history is asked from the app. */
    suspend fun events(from: Long, to: Long = System.currentTimeMillis(), hide: (String) -> String = { it }): List<TimelineEvent> {
        val out = ArrayList<TimelineEvent>()
        synchronized(recorded) { recorded.filterTo(out) { it.time in from..to } }
        LogService.getInstance(ctx).snapshot().filter { it.timestamp in from..to }.forEach { e ->
            val error = e.level >= LogLevel.ERROR
            out += TimelineEvent(
                e.timestamp, if (error) Lane.ERROR else Lane.LOG,
                "${e.level.name.lowercase()}: ${hide(e.text).lineSequence().first().take(160)}",
                detail = hide(e.text).take(4000) + e.stack.take(8).joinToString("") { "\n  at ${it.functionName} (${it.file}:${it.line})" },
                warning = error || e.level == LogLevel.WARN, location = e.location,
            )
        }
        NetworkService.getInstance(ctx).all().forEach { r ->
            val start = r.wallTimeMillis
            val end = r.durationMillis?.let { start + it }
            if (start > to || (end ?: start) < from) return@forEach
            val outcome = r.error ?: r.status?.toString() ?: "pending"
            out += TimelineEvent(
                start, Lane.NETWORK, "${r.method} ${r.name} → $outcome${r.durationMillis?.let { " ($it ms)" }.orEmpty()}",
                detail = "${r.method} ${r.url}\nStatus: $outcome ${r.statusText}${r.durationMillis?.let { "\nDuration: $it ms" }.orEmpty()}",
                end = end, warning = r.error != null || (r.status ?: 0) >= 400, requestId = r.id,
            )
        }
        PerformanceService.getInstance(ctx).slow.value.filter { it.time in from..to }.forEach { c ->
            out += TimelineEvent(
                c.time, Lane.PERFORMANCE, "Slow commit %.0f ms".format(Locale.ROOT, c.ms),
                detail = c.components.take(8).joinToString("\n") { "%s %.1f ms".format(Locale.ROOT, it.name, it.ms) },
                end = c.time + c.ms.toLong(), warning = c.ms > 50,
            )
        }
        PerformanceService.getInstance(ctx).points.value.filter { it.time in from..to && (it.longestFrameMs ?: 0.0) > LONG_FRAME_MS }.forEach { p ->
            out += TimelineEvent(p.time, Lane.PERFORMANCE, "JS thread blocked %.0f ms".format(Locale.ROOT, p.longestFrameMs), warning = true)
        }
        CrashService.getInstance(ctx).crashes.value.forEach { c ->
            val t = c.time.toInstant().toEpochMilli()
            if (t in from..to) out += TimelineEvent(
                t, Lane.ERROR, "Crash: ${c.title}", detail = listOfNotNull(c.reason, c.frames.take(12).joinToString("\n") { it.text }).joinToString("\n"),
                warning = true, location = c.frames.firstOrNull { it.ours && it.file != null }?.let { StackFrame(it.text, it.file!!, it.line ?: 1, 0) },
            )
        }
        // The last CPU profile: where the JS thread worked without a pause, and on what.
        dev.dockside.perf.CpuProfiler.getInstance(ctx).profile.value?.let { profile ->
            val origin = profile.wallStart ?: return@let
            profile.busy.forEach { b ->
                val at = origin + b.startMs.toLong()
                if (at !in from..to) return@forEach
                val main = b.main
                out += TimelineEvent(
                    at, Lane.JS, "Busy %.0f ms".format(Locale.ROOT, b.ms) + (main?.let { ": ${it.label}" }.orEmpty()),
                    detail = listOfNotNull(
                        b.ours?.let { "Most of it in your code: ${it.label} (${it.file}:${it.line})" },
                        b.top?.takeIf { it != b.ours }?.let { "Most time overall: ${it.label}${if (it.file.startsWith("/")) " (${it.file}:${it.line})" else ""}" },
                    ).joinToString("\n").ifEmpty { null },
                    end = origin + b.endMs.toLong(), warning = b.ms >= LONG_FRAME_MS,
                    location = main?.takeIf { it.file.startsWith("/") }?.let { StackFrame(it.label, it.file, it.line, it.column) },
                )
            }
        }
        if (RuntimeBridge.getInstance(ctx).client != null) {
            val sources = withTimeoutOrNull(STATE_TIMEOUT_MS) { runCatching { StateService.getInstance(ctx).list() }.getOrNull() }.orEmpty()
            sources.forEach { s ->
                // "(found)" marks when Dockside first saw the store, not something the app did.
                s.history.filter { it.time in from..to && it.label != "(found)" }.forEach { e ->
                    out += TimelineEvent(
                        e.time, Lane.STATE, "${s.name}: ${e.label}",
                        detail = (e.payload?.let { "Payload: ${hide(it.toString()).take(1000)}\n" }.orEmpty()) +
                            e.changes.take(12).joinToString("\n") { c -> "${c.kind} ${c.pathText}: ${c.before?.toString()?.let(hide)?.take(100) ?: "-"} → ${c.after?.toString()?.let(hide)?.take(100) ?: "-"}" },
                    )
                }
            }
        }
        return out.sortedBy { it.time }
    }

    /** Freezes the instant replay and the events of the same time (the last [seconds] without a replay). */
    suspend fun capture(seconds: Int = 30): TimelineCapture {
        val now = System.currentTimeMillis()
        val frames = RecordingService.getInstance(ctx).replayFrames()
        val start = minOf(frames.firstOrNull()?.wallMillis ?: Long.MAX_VALUE, now - seconds * 1000L)
        val runner = AppRunner.getInstance(ctx)
        val device = dev.dockside.device.DeviceManager.getInstance(ctx).selected.value
        val capture = TimelineCapture(
            capturedAt = now, start = start, end = now, frames = frames, events = events(start, now),
            app = runner.app?.name ?: ctx.name,
            device = device?.label ?: "No device",
            cpu = dev.dockside.perf.CpuProfiler.getInstance(ctx).profile.value?.takeIf { p ->
                p.wallStart?.let { it < now && it + p.durationMs.toLong() > start } == true
            },
        )
        _capture.value = capture
        return capture
    }

    companion object : ServiceKey<TimelineService>(::TimelineService) {
        private const val MAX_RECORDED = 2000
        private const val LONG_FRAME_MS = 100.0
        private const val STATE_TIMEOUT_MS = 5000L

        /** The events as text, one per line, timed from [end] (−12.3 s). */
        fun describe(events: List<TimelineEvent>, end: Long, details: Boolean = false): String =
            events.joinToString("\n") { e ->
                val at = "%+.1fs".format(Locale.ROOT, (e.time - end) / 1000.0)
                val mark = if (e.warning) " ⚠" else ""
                val where = e.location?.let { "  (${it.file}:${it.line})" }.orEmpty()
                "$at\t${e.lane.label}$mark\t${e.title}$where" + if (details && e.detail != null) "\n    " + e.detail.replace("\n", "\n    ") else ""
            }.ifEmpty { "Nothing happened in that time." }
    }
}
