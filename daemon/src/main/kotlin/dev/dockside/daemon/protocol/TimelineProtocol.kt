package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/**
 * Something that happened in the app at [time] (wall clock, ms), lasting until [end] for requests and busy stretches.
 * [lane] is one of input, route, app, log, network, state, js, performance, error; [laneLabel] its name to show.
 * [location] opens the code, [requestId] the request in Network.
 */
@Serializable
data class TimelineEventView(
    val time: Long,
    val lane: String,
    val laneLabel: String,
    val title: String,
    val detail: String? = null,
    val end: Long? = null,
    val warning: Boolean = false,
    val location: SourceLocation? = null,
    val requestId: String? = null,
)

/** A function of a CPU profile; [kind] gives its colour: gc, engine, ours, react-native, react, library or other. */
@Serializable
data class CpuFrameInfo(
    val name: String,
    val label: String,
    val file: String,
    val line: Int,
    val column: Int,
    val kind: String,
    val library: String? = null,
    val where: String,
)

/** A call on the JS thread from [startMs] to [endMs] after the profile's start, [depth] calls deep; [frame] indexes the frame table. */
@Serializable
data class CpuSpanInfo(val depth: Int, val startMs: Double, val endMs: Double, val frame: Int)

/** The calls of the CPU profile recorded during a capture, drawn under the lanes from [wallStart] (wall clock, ms). */
@Serializable
data class CpuLaneData(val wallStart: Long, val frames: List<CpuFrameInfo>, val spans: List<CpuSpanInfo>)

/** A frame of the instant replay: its [index] in the capture and when it was shown ([t], wall clock, ms). */
@Serializable
data class TimelineFrameRef(val index: Int, val t: Long)

/**
 * The replay's frames (fetched one by one with `timeline.frame`) and the events from [start] to [end], frozen at
 * [capturedAt]; [captureId] names it for `timeline.frame`.
 */
@Serializable
data class TimelineCaptureInfo(
    val captureId: String,
    val capturedAt: Long,
    val start: Long,
    val end: Long,
    val app: String,
    val device: String,
    val frames: List<TimelineFrameRef>,
    val events: List<TimelineEventView>,
    val cpu: CpuLaneData? = null,
)

/** The last capture, or none yet. */
@Serializable
data class TimelineCurrent(val capture: TimelineCaptureInfo? = null)

@Serializable
data class TimelineCaptureParams(val seconds: Int? = null)

@Serializable
data class TimelineFrameParams(val captureId: String, val index: Int)

/** A replay frame as JPEG, in base64. */
@Serializable
data class TimelineFrame(val jpegBase64: String)

@Serializable
data class TimelineEventsParams(val from: Long, val to: Long? = null, val details: Boolean? = null)

/** The events, and the same as text (what the `rn_timeline` tool returns). */
@Serializable
data class TimelineEvents(val events: List<TimelineEventView>, val text: String)

/** Whether the JS thread is being profiled, and why profiling could not start or stop. */
@Serializable
data class CpuState(val recording: Boolean, val error: String? = null)

@Serializable
data class CpuResult(val ok: Boolean, val error: String? = null)

@Serializable
data class BugReportParams(val captureId: String, val path: String, val note: String? = null)

@Serializable
data class BugReportSaved(val path: String)

@Serializable
data class CaptureRef(val captureId: String)

@Serializable
data class BugReportName(val name: String)

object TimelineProtocol {
    /** Freezes the instant replay and the events of the same time (the last [TimelineCaptureParams.seconds], 30 by default, without a replay). */
    val capture = Method("timeline.capture", TimelineCaptureParams.serializer(), TimelineCaptureInfo.serializer())

    /** The last capture, for a view opened later. */
    val current = Method("timeline.current", EMPTY, TimelineCurrent.serializer())

    /** One replay frame of a capture; refused when that capture was replaced. */
    val frame = Method("timeline.frame", TimelineFrameParams.serializer(), TimelineFrame.serializer())

    /** The events of a time range, as `rn_timeline` gives them. */
    val eventsIn = Method("timeline.events", TimelineEventsParams.serializer(), TimelineEvents.serializer())

    /** Saves the capture as one HTML file (the replay, every event, request details with credentials hidden). */
    val exportBugReport = Method("timeline.exportBugReport", BugReportParams.serializer(), BugReportSaved.serializer())

    /** The report's default file name: "Bug report <app> <date>.html". */
    val bugReportName = Method("timeline.bugReportName", CaptureRef.serializer(), BugReportName.serializer())

    val all = listOf(capture, current, frame, eventsIn, exportBugReport, bugReportName)

    /** A capture was made (here, by Stop and Capture, or by an agent's `rn_timeline`). */
    val captured = Event("timeline/captured", TimelineCaptureInfo.serializer())

    val events = listOf(captured)
}

/** Profiling the JS thread; the CPU profiler's view adds its own methods (docs/vscode/understand/cpu-profiler.md). */
object CpuProtocol {
    /** Starts sampling the JS thread (Hermes). */
    val start = Method("cpu.start", EMPTY, CpuResult.serializer())

    /** Stops sampling and reads the profile, kept for the Timeline's next capture. */
    val stop = Method("cpu.stop", EMPTY, CpuResult.serializer())

    val getState = Method("cpu.getState", EMPTY, CpuState.serializer())

    val all = listOf(start, stop, getState)

    val state = Event("cpu/state", CpuState.serializer())

    val events = listOf(state)
}
