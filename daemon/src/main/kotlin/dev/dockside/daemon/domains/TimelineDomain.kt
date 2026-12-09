package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.BugReportName
import dev.dockside.daemon.protocol.BugReportSaved
import dev.dockside.daemon.protocol.CpuFrameInfo
import dev.dockside.daemon.protocol.CpuLaneData
import dev.dockside.daemon.protocol.CpuProtocol
import dev.dockside.daemon.protocol.CpuResult
import dev.dockside.daemon.protocol.CpuSpanInfo
import dev.dockside.daemon.protocol.CpuState
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.protocol.TimelineCaptureInfo
import dev.dockside.daemon.protocol.TimelineCurrent
import dev.dockside.daemon.protocol.TimelineEventView
import dev.dockside.daemon.protocol.TimelineEvents
import dev.dockside.daemon.protocol.TimelineFrame
import dev.dockside.daemon.protocol.TimelineFrameRef
import dev.dockside.daemon.protocol.TimelineProtocol
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.network.NetworkService
import dev.dockside.perf.CpuFrame
import dev.dockside.perf.CpuProfile
import dev.dockside.perf.CpuProfiler
import dev.dockside.recording.RecordingService
import dev.dockside.timeline.BugReport
import dev.dockside.timeline.TimelineCapture
import dev.dockside.timeline.TimelineEvent
import dev.dockside.timeline.TimelineService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Base64

/**
 * The Timeline tab (requests `timeline.…` and `cpu.start` / `cpu.stop`, events `timeline/captured` and `cpu/state`):
 * the instant replay and every event of the same time, and the JS thread profiled while the problem is reproduced.
 */
class TimelineDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = TimelineService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(TimelineProtocol.capture) { p ->
            val seconds = p.seconds ?: 30
            if (seconds !in 1..120) throw RpcException(RpcErrors.INVALID_PARAMS, "Capture 1 to 120 seconds.")
            infoOf(service().capture(seconds))
        }
        connection.handle(TimelineProtocol.current) { TimelineCurrent(service().capture.value?.let(::infoOf)) }
        connection.handle(TimelineProtocol.frame) { p ->
            val capture = captureOf(p.captureId)
            val frame = capture.frames.getOrNull(p.index) ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No frame ${p.index}.")
            TimelineFrame(Base64.getEncoder().encodeToString(frame.jpeg))
        }
        connection.handle(TimelineProtocol.exportBugReport) { p ->
            val capture = captureOf(p.captureId)
            val file = File(p.path)
            if (!file.isAbsolute) throw RpcException(RpcErrors.INVALID_PARAMS, "The path is not absolute.")
            val requests = NetworkService.getInstance(context()).all()
            withContext(Dispatchers.IO) {
                runCatching { BugReport.export(capture, file, requests, p.note.orEmpty()) }
                    .onFailure { throw RpcException(RpcErrors.INTERNAL_ERROR, it.message ?: it.javaClass.simpleName) }
            }
            BugReportSaved(file.path)
        }
        connection.handle(TimelineProtocol.bugReportName) { p -> BugReportName(BugReport.defaultName(captureOf(p.captureId))) }
        connection.handle(TimelineProtocol.eventsIn) { p ->
            val to = p.to ?: System.currentTimeMillis()
            if (p.from > to) throw RpcException(RpcErrors.INVALID_PARAMS, "from is after to.")
            val events = service().events(p.from, to)
            TimelineEvents(events.map(::eventOf), TimelineService.describe(events, to, p.details == true))
        }
        connection.handle(CpuProtocol.start) {
            val profiler = CpuProfiler.getInstance(context())
            if (profiler.recording.value) CpuResult(true) else if (profiler.start()) CpuResult(true) else CpuResult(false, profiler.error.value)
        }
        connection.handle(CpuProtocol.stop) {
            val profiler = CpuProfiler.getInstance(context())
            if (!profiler.recording.value) CpuResult(false, "The JS thread is not being profiled.")
            else if (profiler.stop() != null) CpuResult(true) else CpuResult(false, profiler.error.value)
        }
        connection.handle(CpuProtocol.getState) {
            val profiler = CpuProfiler.getInstance(context())
            CpuState(profiler.recording.value, profiler.error.value)
        }
    }

    private fun captureOf(id: String): TimelineCapture = service().capture.value?.takeIf { idOf(it) == id }
        ?: throw RpcException(RpcErrors.INVALID_PARAMS, "That capture was replaced by a newer one.")

    override fun start(ctx: DocksideContext, events: EventHub) {
        // The instant replay fills from the project's start, and the timeline records input, routes and the app's lifecycle.
        RecordingService.getInstance(ctx)
        val timeline = TimelineService.getInstance(ctx)
        // The initial null is skipped; a drop(1) would also skip a capture made before this collector subscribed.
        timeline.capture.filterNotNull().onEach { events.send(TimelineProtocol.captured, infoOf(it)) }.launchIn(ctx.scope)
        val profiler = CpuProfiler.getInstance(ctx)
        combine(profiler.recording, profiler.error) { recording, error -> CpuState(recording, error) }
            .onEach { events.send(CpuProtocol.state, it) }.launchIn(ctx.scope)
    }

    companion object {
        fun idOf(capture: TimelineCapture): String = capture.capturedAt.toString()

        fun infoOf(capture: TimelineCapture) = TimelineCaptureInfo(
            captureId = idOf(capture),
            capturedAt = capture.capturedAt,
            start = capture.start,
            end = capture.end,
            app = capture.app,
            device = capture.device,
            frames = capture.frames.mapIndexed { i, f -> TimelineFrameRef(i, f.wallMillis) },
            events = capture.events.map(::eventOf),
            cpu = capture.cpu?.let(::cpuOf),
        )

        fun eventOf(e: TimelineEvent) = TimelineEventView(
            time = e.time,
            lane = e.lane.name.lowercase(),
            laneLabel = e.lane.label,
            title = e.title,
            detail = e.detail,
            end = e.end,
            warning = e.warning,
            location = e.location?.takeIf { it.file.startsWith("/") }?.let { SourceLocation(it.file, maxOf(1, it.line), maxOf(0, it.column)) },
            requestId = e.requestId,
        )

        /** The profile's calls with a frame table: a profile has thousands of spans over a few hundred functions. */
        fun cpuOf(profile: CpuProfile): CpuLaneData? {
            val start = profile.wallStart ?: return null
            val index = HashMap<CpuFrame, Int>()
            val frames = ArrayList<CpuFrameInfo>()
            val spans = profile.spans.map { s ->
                val i = index.getOrPut(s.frame) {
                    frames += frameOf(s.frame)
                    frames.size - 1
                }
                CpuSpanInfo(s.depth, s.startMs, s.endMs, i)
            }
            return CpuLaneData(start, frames, spans)
        }

        fun frameOf(f: CpuFrame) = CpuFrameInfo(f.name, f.label, f.file, f.line, f.column, f.kind, f.library, f.where)
    }
}
