package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** One second of the graphs; null: not measured on this platform or in this window. */
@Serializable
data class PerfPointInfo(
    val time: Long,
    val jsFps: Int? = null,
    /** Share of the time the JS thread was blocked (0..1). */
    val jsLoad: Double? = null,
    val heapMb: Double? = null,
    val longestFrameMs: Double? = null,
    val uiFps: Double? = null,
    /** Janky share of the UI frames (0..1). */
    val jank: Double? = null,
    /** The app process's CPU, % of one core. */
    val cpu: Double? = null,
    val memoryMb: Double? = null,
)

/** A component of a slow commit; [site] is where the fiber was created, opened with `perf.openSite`. */
@Serializable
data class SlowComponentInfo(val id: Int, val name: String, val ms: Double, val site: JsonObject? = null)

/** A commit slower than a frame (16 ms), its slowest components first. */
@Serializable
data class SlowCommitInfo(val time: Long, val ms: Double, val components: List<SlowComponentInfo>)

/** A component in a render profile: how often and how long it rendered, and why (reason to count). */
@Serializable
data class ProfiledComponentInfo(
    val id: Int,
    val name: String,
    val renders: Int,
    val totalMs: Double,
    val maxMs: Double,
    val reasons: Map<String, Int>,
    val site: JsonObject? = null,
)

@Serializable
data class RenderProfileInfo(val seconds: Double, val commits: Int, val components: List<ProfiledComponentInfo>)

/** Objects of one kind created since the heap baseline and still alive; [path] what holds one, [site] the function that keeps them. */
@Serializable
data class HeapGrowthInfo(val group: String, val count: Int, val bytes: Long, val path: List<String>? = null, val site: SourceLocation? = null)

/** A launch from Dockside, split in parts (ms); [ratio] compares it with the median of the five before on the device. */
@Serializable
data class StartupRunInfo(
    val time: Long,
    val device: String,
    val nativeMs: Long? = null,
    val bundleMs: Long? = null,
    val screenMs: Long? = null,
    val totalMs: Long? = null,
    val appMs: Long? = null,
    val ratio: Double? = null,
)

@Serializable
data class PerfState(val running: Boolean, val profiling: Boolean, val outlines: Boolean)

/** What a view opened later shows: the recorded points and slow commits, the last render profile and heap comparison. */
@Serializable
data class PerfSnapshot(
    val running: Boolean,
    val profiling: Boolean,
    val outlines: Boolean,
    val points: List<PerfPointInfo>,
    val slow: List<SlowCommitInfo>,
    val profile: RenderProfileInfo? = null,
    val growth: List<HeapGrowthInfo>? = null,
)

/** New points; [reset]: the graphs were cleared first. */
@Serializable
data class PerfPoints(val points: List<PerfPointInfo>, val reset: Boolean = false)

@Serializable
data class PerfSlow(val commits: List<SlowCommitInfo>, val reset: Boolean = false)

@Serializable
data class PerfResult(val ok: Boolean, val error: String? = null)

@Serializable
data class RenderProfileResult(val profile: RenderProfileInfo? = null, val error: String? = null)

@Serializable
data class OpenSiteParams(val site: JsonObject, val name: String)

@Serializable
data class SiteOpened(val opened: Boolean, val error: String? = null)

@Serializable
data class HeapCompareParams(val limit: Int? = null)

/** [growth] null with [error]: no baseline, or the snapshot could not be taken. */
@Serializable
data class HeapCompared(val growth: List<HeapGrowthInfo>? = null, val summary: String? = null, val error: String? = null)

@Serializable
data class StartupRuns(val runs: List<StartupRunInfo>)

@Serializable
data class OutlinesParams(val on: Boolean)

/** Components that re-rendered just now, as fractions of the screen; the device view fades them. */
@Serializable
data class RenderOutlineItem(val x: Double, val y: Double, val width: Double, val height: Double, val name: String, val count: Int)

@Serializable
data class RenderOutlines(val items: List<RenderOutlineItem>)

/** The performance monitor, render profile and slow commits (docs/vscode/understand/performance.md). */
object PerfProtocol {
    /** Samples the app every second until `perf.stop`. */
    val start = Method("perf.start", EMPTY, EMPTY)
    val stop = Method("perf.stop", EMPTY, EMPTY)

    /** Clears the graphs and slow commits. */
    val clear = Method("perf.clear", EMPTY, EMPTY)
    val snapshot = Method("perf.snapshot", EMPTY, PerfSnapshot.serializer())

    /** Records every render and why it happened, until `perf.stopRenderProfile`. */
    val startRenderProfile = Method("perf.startRenderProfile", EMPTY, PerfResult.serializer())
    val stopRenderProfile = Method("perf.stopRenderProfile", EMPTY, RenderProfileResult.serializer())

    /** Opens where a component of a slow commit or render profile was created (symbolicated on demand). */
    val openSite = Method("perf.openSite", OpenSiteParams.serializer(), SiteOpened.serializer())

    val all = listOf(start, stop, clear, snapshot, startRenderProfile, stopRenderProfile, openSite)

    val state = Event("perf/state", PerfState.serializer())
    val points = Event("perf/points", PerfPoints.serializer())
    val slow = Event("perf/slow", PerfSlow.serializer())

    /** A render profile was made (here, or by an agent). */
    val profile = Event("perf/profile", RenderProfileInfo.serializer())

    val events = listOf(state, points, slow, profile)
}

/** Heap growth between two Hermes heap snapshots. */
object MemoryProtocol {
    /** Collects garbage and snapshots the heap: what `memory.compare` compares with. */
    val baseline = Method("memory.baseline", EMPTY, PerfResult.serializer())
    val compare = Method("memory.compare", HeapCompareParams.serializer(), HeapCompared.serializer())

    val all = listOf(baseline, compare)

    /** The heap was compared with the baseline (here, or by an agent's `rn_memory`). */
    val growth = Event("memory/growth", HeapCompared.serializer())
    val events = listOf(growth)
}

/** Startup time of each launch from Dockside, kept per project. */
object StartupProtocol {
    val list = Method("startup.list", EMPTY, StartupRuns.serializer())
    val all = listOf(list)

    /** A launch was measured. */
    val run = Event("startup/run", StartupRunInfo.serializer())
    val events = listOf(run)
}

/** Outlines on the device around components as they re-render. */
object RendersProtocol {
    val setOutlines = Method("renders.setOutlines", OutlinesParams.serializer(), EMPTY)
    val all = listOf(setOutlines)

    val outlines = Event("renders/outlines", RenderOutlines.serializer())
    val events = listOf(outlines)
}
