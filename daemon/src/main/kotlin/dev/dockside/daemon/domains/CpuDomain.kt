package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.CpuBusyInfo
import dev.dockside.daemon.protocol.CpuCurrent
import dev.dockside.daemon.protocol.CpuFrameInfo
import dev.dockside.daemon.protocol.CpuFunctionInfo
import dev.dockside.daemon.protocol.CpuNodeInfo
import dev.dockside.daemon.protocol.CpuProfileChanged
import dev.dockside.daemon.protocol.CpuProfileView
import dev.dockside.daemon.protocol.CpuProtocol
import dev.dockside.daemon.protocol.CpuResult
import dev.dockside.daemon.protocol.CpuState
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.perf.CpuFrame
import dev.dockside.perf.CpuNode
import dev.dockside.perf.CpuProfile
import dev.dockside.perf.CpuProfiler
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.io.File

/**
 * The CPU profiler (docs/vscode/understand/cpu-profiler.md): sampling the JS thread, opening a `.cpuprofile`, and
 * the profile as a flattened call tree for the flame graph. The Timeline draws the same profile's calls.
 */
class CpuDomain(private val context: () -> DocksideContext) : Domain {
    private fun profiler() = CpuProfiler.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(CpuProtocol.start) {
            val profiler = profiler()
            if (profiler.recording.value) CpuResult(true) else if (profiler.start()) CpuResult(true) else CpuResult(false, profiler.error.value)
        }
        connection.handle(CpuProtocol.stop) {
            val profiler = profiler()
            if (!profiler.recording.value) CpuResult(false, "The JS thread is not being profiled.")
            else if (profiler.stop() != null) CpuResult(true) else CpuResult(false, profiler.error.value)
        }
        connection.handle(CpuProtocol.getState) { CpuState(profiler().recording.value, profiler().error.value) }
        connection.handle(CpuProtocol.profileFor) { p ->
            if (p.millis !in 1..300_000) throw RpcException(RpcErrors.INVALID_PARAMS, "Profile 1 ms to 5 minutes.")
            val profiler = profiler()
            if (profiler.recording.value) throw RpcException(RpcErrors.INVALID_PARAMS, "The JS thread is already being profiled.")
            CpuCurrent(profiler.profileFor(p.millis)?.let(::viewOf), profiler.error.value)
        }
        connection.handle(CpuProtocol.load) { p ->
            val file = File(p.path)
            if (!file.isAbsolute) throw RpcException(RpcErrors.INVALID_PARAMS, "The path is not absolute.")
            if (!file.isFile) throw RpcException(RpcErrors.INVALID_PARAMS, "${file.name} does not exist.")
            val profiler = profiler()
            val loaded = profiler.load(file)
            CpuCurrent(loaded?.let(::viewOf), if (loaded == null) profiler.error.value else null)
        }
        connection.handle(CpuProtocol.current) { CpuCurrent(profiler().profile.value?.let(::viewOf), profiler().error.value) }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val profiler = CpuProfiler.getInstance(ctx)
        combine(profiler.recording, profiler.error) { recording, error -> CpuState(recording, error) }
            .onEach { events.send(CpuProtocol.state, it) }.launchIn(ctx.scope)
        profiler.profile.filterNotNull().onEach { events.send(CpuProtocol.profile, CpuProfileChanged(true)) }.launchIn(ctx.scope)
    }

    companion object {
        /** Calls deeper than this are left out, as the plugin's flame graph does. */
        private const val MAX_DEPTH = 400
        private const val FUNCTIONS = 300

        fun viewOf(profile: CpuProfile): CpuProfileView {
            val index = HashMap<CpuFrame, Int>()
            val frames = ArrayList<CpuFrameInfo>()
            fun frame(f: CpuFrame): Int = index.getOrPut(f) {
                frames += TimelineDomain.frameOf(f)
                frames.size - 1
            }
            val nodes = ArrayList<CpuNodeInfo>()
            // Depth first with an explicit stack: a deep profile would overflow a recursive walk.
            val stack = ArrayDeque<Triple<CpuNode, Int, Int>>().apply { add(Triple(profile.root, -1, 0)) }
            while (stack.isNotEmpty()) {
                val (n, parent, depth) = stack.removeLast()
                nodes += CpuNodeInfo(frame(n.frame), parent, n.selfMs, n.totalMs)
                if (depth >= MAX_DEPTH) continue
                val me = nodes.size - 1
                for (c in n.children.asReversed()) stack.addLast(Triple(c, me, depth + 1))
            }
            val functions = profile.functions.filter { it.frame.name != "(idle)" }.take(FUNCTIONS)
                .map { CpuFunctionInfo(frame(it.frame), it.selfMs, it.totalMs) }
            val busy = profile.busy.map { b -> CpuBusyInfo(b.startMs, b.endMs, b.top?.let(::frame), b.ours?.let(::frame)) }
            return CpuProfileView(profile.durationMs, profile.busyMs, profile.file?.path, profile.wallStart, frames, nodes, functions, busy)
        }
    }
}
