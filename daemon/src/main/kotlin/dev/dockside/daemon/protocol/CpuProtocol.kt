package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** Whether the JS thread is being profiled, and why profiling could not start or stop. */
@Serializable
data class CpuState(val recording: Boolean, val error: String? = null)

@Serializable
data class CpuResult(val ok: Boolean, val error: String? = null)

/** A node of the call tree: [frame] indexes the frame table, [parent] the node list (-1 for the root, node 0). */
@Serializable
data class CpuNodeInfo(val frame: Int, val parent: Int, val selfMs: Double, val totalMs: Double)

/** A function's time across the profile: [selfMs] in its own code, [totalMs] with what it called. */
@Serializable
data class CpuFunctionInfo(val frame: Int, val selfMs: Double, val totalMs: Double)

/** A stretch the JS thread worked without a pause; [top] and [ours] index the frame table. */
@Serializable
data class CpuBusyInfo(val startMs: Double, val endMs: Double, val top: Int? = null, val ours: Int? = null)

/**
 * A CPU profile for the flame graph: the call tree flattened in depth-first order over a frame table (a profile has
 * thousands of nodes over a few hundred functions), the functions by self time (the top 300, without `(idle)`), and
 * the busy stretches. [file] is the saved `.cpuprofile`; [wallStart] when it started (wall clock, ms), null for a
 * file opened later.
 */
@Serializable
data class CpuProfileView(
    val durationMs: Double,
    val busyMs: Double,
    val file: String? = null,
    val wallStart: Long? = null,
    val frames: List<CpuFrameInfo>,
    val nodes: List<CpuNodeInfo>,
    val functions: List<CpuFunctionInfo>,
    val busy: List<CpuBusyInfo>,
)

/** The profile shown, or none; [error] says why the last start, stop or load failed. */
@Serializable
data class CpuCurrent(val profile: CpuProfileView? = null, val error: String? = null)

@Serializable
data class CpuProfileForParams(val millis: Long)

@Serializable
data class CpuLoadParams(val path: String)

@Serializable
data class CpuProfileChanged(val hasProfile: Boolean)

/** Profiling the JS thread (docs/vscode/understand/cpu-profiler.md); the Timeline draws the same profile's calls. */
object CpuProtocol {
    /** Starts sampling the JS thread (Hermes). */
    val start = Method("cpu.start", EMPTY, CpuResult.serializer())

    /** Stops sampling and reads the profile, kept for the Timeline's next capture and shown by `cpu.current`. */
    val stop = Method("cpu.stop", EMPTY, CpuResult.serializer())

    val getState = Method("cpu.getState", EMPTY, CpuState.serializer())

    /** Profiles for [CpuProfileForParams.millis] and returns the profile. */
    val profileFor = Method("cpu.profileFor", CpuProfileForParams.serializer(), CpuCurrent.serializer())

    /** Opens a `.cpuprofile` file (saved by Dockside or Chrome DevTools); it becomes the profile shown. */
    val load = Method("cpu.load", CpuLoadParams.serializer(), CpuCurrent.serializer())

    /** The last profile made or opened. */
    val current = Method("cpu.current", EMPTY, CpuCurrent.serializer())

    val all = listOf(start, stop, getState, profileFor, load, current)

    val state = Event("cpu/state", CpuState.serializer())

    /** A profile was made or opened (here, by the Timeline, or by an agent's `rn_cpu_profile`); read it with `cpu.current`. */
    val profile = Event("cpu/profile", CpuProfileChanged.serializer())

    val events = listOf(state, profile)
}
