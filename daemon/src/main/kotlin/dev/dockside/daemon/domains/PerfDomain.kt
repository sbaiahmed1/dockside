package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changesFrom
import dev.dockside.daemon.events.changes
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.protocol.HeapCompared
import dev.dockside.daemon.protocol.HeapGrowthInfo
import dev.dockside.daemon.protocol.MemoryProtocol
import dev.dockside.daemon.protocol.PerfPointInfo
import dev.dockside.daemon.protocol.PerfPoints
import dev.dockside.daemon.protocol.PerfProtocol
import dev.dockside.daemon.protocol.PerfResult
import dev.dockside.daemon.protocol.PerfSlow
import dev.dockside.daemon.protocol.PerfSnapshot
import dev.dockside.daemon.protocol.PerfState
import dev.dockside.daemon.protocol.ProfiledComponentInfo
import dev.dockside.daemon.protocol.RenderOutlineItem
import dev.dockside.daemon.protocol.RenderOutlines
import dev.dockside.daemon.protocol.RenderProfileInfo
import dev.dockside.daemon.protocol.RenderProfileResult
import dev.dockside.daemon.protocol.RendersProtocol
import dev.dockside.daemon.protocol.SiteOpened
import dev.dockside.daemon.protocol.SlowCommitInfo
import dev.dockside.daemon.protocol.SlowComponentInfo
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.protocol.StartupProtocol
import dev.dockside.daemon.protocol.StartupRunInfo
import dev.dockside.daemon.protocol.StartupRuns
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.perf.PerfPoint
import dev.dockside.perf.PerformanceService
import dev.dockside.perf.RenderProfile
import dev.dockside.perf.SlowCommit
import dev.dockside.perf.StartupService
import dev.dockside.renders.RenderOutlineService
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Performance (docs/vscode/understand/performance.md): the monitor's points and slow commits, the render profile,
 * heap growth, startup times and the re-render outlines on the device. The CPU profile is [CpuDomain]'s.
 */
class PerfDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = PerformanceService.getInstance(context())

    private fun notConnected() = RuntimeBridge.getInstance(context()).client == null

    override fun register(connection: RpcConnection) {
        connection.handle(PerfProtocol.start) {
            service().start()
            Empty
        }
        connection.handle(PerfProtocol.stop) {
            service().stop()
            Empty
        }
        connection.handle(PerfProtocol.clear) {
            service().clear()
            Empty
        }
        connection.handle(PerfProtocol.snapshot) {
            val s = service()
            PerfSnapshot(
                s.running.value, s.profiling.value, RenderOutlineService.getInstance(context()).enabled.value,
                s.points.value.map(::pointOf), s.slow.value.map(::slowOf), s.profile.value?.let(::profileOf), s.growth.value?.map(::growthOf),
            )
        }
        connection.handle(PerfProtocol.startRenderProfile) {
            if (notConnected()) PerfResult(false, NOT_CONNECTED)
            else if (service().startProfile()) PerfResult(true) else PerfResult(false, "The app did not start profiling renders.")
        }
        connection.handle(PerfProtocol.stopRenderProfile) {
            if (!service().profiling.value) return@handle RenderProfileResult(error = "Renders are not being profiled.")
            service().stopProfile()?.let { RenderProfileResult(profileOf(it)) } ?: RenderProfileResult(error = "The app did not send the render profile.")
        }
        connection.handle(PerfProtocol.openSite) { p ->
            val inspector = InspectorService.getInstance(context())
            val location = runCatching { inspector.location(p.site) }.getOrNull() ?: return@handle SiteOpened(false, "No source location for ${p.name}.")
            if (inspector.open(InspectedComponent(p.name, false, location))) SiteOpened(true) else SiteOpened(false, "${location.file} is not in this project.")
        }
        connection.handle(MemoryProtocol.baseline) {
            if (notConnected()) PerfResult(false, NOT_CONNECTED)
            else if (service().heapBaseline()) PerfResult(true) else PerfResult(false, "The heap snapshot could not be taken.")
        }
        connection.handle(MemoryProtocol.compare) { p ->
            val s = service()
            if (notConnected()) return@handle HeapCompared(error = NOT_CONNECTED)
            val growth = s.heapCompare(p.limit?.coerceIn(1, 200) ?: 30)
                ?: return@handle HeapCompared(error = if (!s.hasBaseline) "Take a heap baseline first." else "The heap snapshot could not be taken.")
            HeapCompared(growth.map(::growthOf), s.lastHeapSummary)
        }
        connection.handle(StartupProtocol.list) {
            val runs = StartupService.getInstance(context()).runs.value
            StartupRuns(runs.map { runOf(it, runs) })
        }
        connection.handle(RendersProtocol.setOutlines) { p ->
            RenderOutlineService.getInstance(context()).setEnabled(p.on)
            Empty
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = PerformanceService.getInstance(ctx)
        val outlines = RenderOutlineService.getInstance(ctx)
        combine(service.running, service.profiling, outlines.enabled) { running, profiling, on -> PerfState(running, profiling, on) }
            .changesFrom(PerfState(service.running.value, service.profiling.value, outlines.enabled.value)).onEach { events.send(PerfProtocol.state, it) }.launchIn(ctx.scope)

        // Only what is new since the last event; an emptied list (Clear) resets the view.
        var pointsSent = 0L
        service.points.changes().onEach { points ->
            if (points.isEmpty()) {
                if (pointsSent != 0L) events.send(PerfProtocol.points, PerfPoints(emptyList(), reset = true))
                pointsSent = 0L
                return@onEach
            }
            val new = points.filter { it.time > pointsSent }
            if (new.isEmpty()) return@onEach
            pointsSent = new.last().time
            events.send(PerfProtocol.points, PerfPoints(new.map(::pointOf)))
        }.launchIn(ctx.scope)
        var slowSent = 0L
        service.slow.changes().onEach { slow ->
            if (slow.isEmpty()) {
                if (slowSent != 0L) events.send(PerfProtocol.slow, PerfSlow(emptyList(), reset = true))
                slowSent = 0L
                return@onEach
            }
            val new = slow.filter { it.time > slowSent }
            if (new.isEmpty()) return@onEach
            slowSent = new.last().time
            events.send(PerfProtocol.slow, PerfSlow(new.map(::slowOf)))
        }.launchIn(ctx.scope)

        service.profile.changes().filterNotNull().onEach { events.send(PerfProtocol.profile, profileOf(it)) }.launchIn(ctx.scope)
        service.growth.changes().filterNotNull().onEach { events.send(MemoryProtocol.growth, HeapCompared(it.map(::growthOf), service.lastHeapSummary)) }.launchIn(ctx.scope)

        // The startup service measures each launch once the app connects: it has to exist before then.
        val startup = StartupService.getInstance(ctx)
        startup.runs.changes().onEach { runs ->
            runs.lastOrNull()?.let { events.send(StartupProtocol.run, runOf(it, runs)) }
        }.launchIn(ctx.scope)

        var outlinesSent = 0L
        outlines.version.changes().onEach {
            val fresh = outlines.visible().map { it.first }.filter { it.timeMillis > outlinesSent }
            if (fresh.isEmpty()) return@onEach
            outlinesSent = fresh.maxOf { it.timeMillis }
            events.send(RendersProtocol.outlines, RenderOutlines(fresh.map { RenderOutlineItem(it.rect.x, it.rect.y, it.rect.width, it.rect.height, it.name, it.count) }))
        }.launchIn(ctx.scope)
    }

    companion object {
        const val NOT_CONNECTED = "The app is not connected. Run it first."

        fun pointOf(p: PerfPoint) = PerfPointInfo(p.time, p.jsFps, p.jsLoad, p.heapMb, p.longestFrameMs, p.uiFps, p.jank, p.cpu, p.memoryMb)

        fun slowOf(c: SlowCommit) = SlowCommitInfo(c.time, c.ms, c.components.map { SlowComponentInfo(it.id, it.name, it.ms, it.site) })

        fun profileOf(p: RenderProfile) = RenderProfileInfo(
            p.seconds, p.commits,
            p.components.map { ProfiledComponentInfo(it.id, it.name, it.renders, it.totalMs, it.maxMs, it.reasons, it.site) },
        )

        fun growthOf(g: PerformanceService.Growth) = HeapGrowthInfo(g.group, g.count, g.bytes, g.path, g.site?.let { SourceLocation(it.file, it.line, it.column) })

        fun runOf(run: StartupService.Run, runs: List<StartupService.Run>) = StartupRunInfo(
            run.time, run.device, run.nativeMs, run.bundleMs, run.screenMs, run.totalMs, run.appMs, StartupService.comparedWithBefore(run, runs),
        )
    }
}
