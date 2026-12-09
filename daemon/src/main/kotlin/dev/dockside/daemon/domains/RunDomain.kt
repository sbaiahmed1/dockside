package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.process.ManagedProcess
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.BuildNote
import dev.dockside.daemon.protocol.Delivered
import dev.dockside.daemon.protocol.Device
import dev.dockside.daemon.protocol.MetroPhase
import dev.dockside.daemon.protocol.MetroStatus
import dev.dockside.daemon.protocol.OutputStream
import dev.dockside.daemon.protocol.ProcessExited
import dev.dockside.daemon.protocol.ProcessKind
import dev.dockside.daemon.protocol.ProcessOutput
import dev.dockside.daemon.protocol.ProcessStarted
import dev.dockside.daemon.protocol.Relaunched
import dev.dockside.daemon.protocol.RunPhase
import dev.dockside.daemon.protocol.RunProtocol
import dev.dockside.daemon.protocol.RunSnapshot
import dev.dockside.daemon.protocol.RunStatus
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.preview.PreviewService
import dev.dockside.logs.NativeLogService
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import dev.dockside.project.MetroState
import dev.dockside.project.RunLog
import dev.dockside.project.RunState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Running the app: core's AppRunner and MetroService (requests `run.…`, events `run/…`, `metro/…`, `process/…`). */
class RunDomain(private val context: () -> DocksideContext) : Domain {
    private val ids = AtomicInteger()
    /** The followed processes still running, by id. */
    private val alive = ConcurrentHashMap<String, ProcessStarted>()

    override fun register(connection: RpcConnection) {
        connection.handle(RunProtocol.getState) {
            val ctx = context()
            val runner = AppRunner.getInstance(ctx)
            val metro = MetroService.getInstance(ctx)
            RunSnapshot(status(runner.state.value), metroStatus(metro.state.value, metro.process.value, metro.note.value), runner.buildNote.value, alive.values.toList())
        }
        connection.handle(RunProtocol.start) {
            AppRunner.getInstance(context()).run(it.forceRebuild)
            Empty
        }
        connection.handle(RunProtocol.stop) {
            val ctx = context()
            AppRunner.getInstance(ctx).cancel()
            MetroService.getInstance(ctx).stop()
            Empty
        }
        connection.handle(RunProtocol.reload) { Delivered(MetroService.getInstance(context()).broadcast("reload")) }
        connection.handle(RunProtocol.openDevMenu) { Delivered(MetroService.getInstance(context()).broadcast("devMenu")) }
        connection.handle(RunProtocol.relaunch) { Relaunched(AppRunner.getInstance(context()).relaunch()) }
        connection.handle(RunProtocol.closePreview) {
            PreviewService.getInstance(context()).close()
            Empty
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val runner = AppRunner.getInstance(ctx)
        val metro = MetroService.getInstance(ctx)
        runner.state.map(::status).distinctUntilChanged().onEach { events.send(RunProtocol.state, it) }.launchIn(ctx.scope)
        runner.buildNote.onEach { events.send(RunProtocol.buildNote, BuildNote(it)) }.launchIn(ctx.scope)
        combine(metro.state, metro.process, metro.note, ::metroStatus).distinctUntilChanged()
            .onEach { events.send(RunProtocol.metroState, it) }.launchIn(ctx.scope)
        val logFile = { kind: ProcessKind -> if (kind == ProcessKind.NATIVE_LOG) null else RunLog.fileFor(ctx, kind.name.lowercase()).path }
        follow(ctx.scope, events, runner.buildProcess, ProcessKind.BUILD, logFile)
        follow(ctx.scope, events, metro.process, ProcessKind.METRO, logFile)
        follow(ctx.scope, events, NativeLogService.getInstance(ctx).process, ProcessKind.NATIVE_LOG, logFile)
    }

    /**
     * Sends each new process of [flow] as `process/started`, then its output from its first line (what it wrote
     * before the flow showed it comes from [ManagedProcess.follow]), then `process/exited`.
     */
    internal fun follow(scope: CoroutineScope, events: EventHub, flow: StateFlow<ManagedProcess?>, kind: ProcessKind, logFile: (ProcessKind) -> String?) {
        val seen = IdentityHashMap<ManagedProcess, Unit>()
        flow.filterNotNull().onEach { process ->
            if (seen.put(process, Unit) != null) return@onEach
            val id = "${kind.name.lowercase()}-${ids.incrementAndGet()}"
            val started = ProcessStarted(id, kind, process.commandLine, logFile(kind))
            val pieces = Channel<Piece>(Channel.UNLIMITED)
            val missed = process.follow(object : ManagedProcess.Listener {
                override fun onOutput(stream: ManagedProcess.Stream, text: String) {
                    pieces.trySend(Piece.Output(stream, text))
                }

                override fun onExit(exitCode: Int) {
                    pieces.trySend(Piece.Exit(exitCode))
                    pieces.close()
                }
            })
            // Ended before (or while) the listener was added: its exit may never reach the listener.
            if (process.isTerminated) {
                pieces.trySend(Piece.Exit(process.exitCode.get()))
                pieces.close()
            }
            alive[id] = started
            scope.launch { relay(events, started, missed, pieces) }
        }.launchIn(scope)
    }

    private sealed interface Piece {
        data class Output(val stream: ManagedProcess.Stream, val text: String) : Piece
        data class Exit(val code: Int) : Piece
    }

    /** Output of one stream that comes in a burst goes out as one message. */
    private suspend fun relay(events: EventHub, started: ProcessStarted, missed: String, pieces: Channel<Piece>) {
        events.send(RunProtocol.processStarted, started)
        if (missed.isNotEmpty()) events.send(RunProtocol.processOutput, ProcessOutput(started.id, OutputStream.STDOUT, missed))
        var exit: Int? = null
        var pending: Piece.Output? = null
        fun flush() {
            pending?.let { events.send(RunProtocol.processOutput, ProcessOutput(started.id, OutputStream.valueOf(it.stream.name), it.text)) }
            pending = null
        }
        for (piece in pieces) {
            when (piece) {
                is Piece.Exit -> exit = piece.code
                is Piece.Output -> {
                    val held = pending
                    pending = if (held != null && held.stream == piece.stream && held.text.length < 32_000) held.copy(text = held.text + piece.text)
                    else { flush(); piece }
                }
            }
            if (pieces.isEmpty) flush()
        }
        flush()
        alive.remove(started.id)
        events.send(RunProtocol.processExited, ProcessExited(started.id, exit))
    }

    companion object {
        fun status(state: RunState): RunStatus = when (state) {
            RunState.Idle -> RunStatus(RunPhase.IDLE)
            is RunState.Working -> RunStatus(RunPhase.WORKING, step = state.step)
            is RunState.Launched -> RunStatus(RunPhase.LAUNCHED, device = Device.of(state.device), appId = state.appId)
            is RunState.Failed -> RunStatus(RunPhase.FAILED, message = state.message)
        }

        fun metroStatus(state: MetroState, process: ManagedProcess?, note: String?): MetroStatus = when (state) {
            MetroState.Stopped -> MetroStatus(MetroPhase.STOPPED)
            is MetroState.Starting -> MetroStatus(MetroPhase.STARTING, port = state.port)
            is MetroState.Running -> MetroStatus(MetroPhase.RUNNING, port = state.port, external = process == null, note = note.takeIf { process == null })
            is MetroState.Failed -> MetroStatus(MetroPhase.FAILED, message = state.message)
        }
    }
}
