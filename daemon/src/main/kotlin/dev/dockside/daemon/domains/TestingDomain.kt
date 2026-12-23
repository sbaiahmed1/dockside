package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.FlowsDir
import dev.dockside.daemon.protocol.MirrorSyncState
import dev.dockside.daemon.protocol.RecordedTest
import dev.dockside.daemon.protocol.SavedTest
import dev.dockside.daemon.protocol.TestProgress
import dev.dockside.daemon.protocol.TestRecording
import dev.dockside.daemon.protocol.TestResult
import dev.dockside.daemon.protocol.TestingProtocol
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.device.DeviceManager
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.testing.Flow
import dev.dockside.testing.FlowRecorder
import dev.dockside.testing.FlowYaml
import dev.dockside.testing.MirrorService
import dev.dockside.testing.MirrorSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Mirroring by element and Maestro flows (docs/vscode/run-debug/mirror-and-test-recording.md), over core
 * [MirrorService] and [FlowRecorder]. The input itself reaches both services through [DeviceDomain]'s handlers.
 */
class TestingDomain(private val context: () -> DocksideContext) : Domain {
    private fun recorder() = FlowRecorder.getInstance(context())

    @Volatile private var events: EventHub? = null

    override fun register(connection: RpcConnection) {
        connection.handle(TestingProtocol.resync) {
            if (DeviceManager.getInstance(context()).mirror.value != null) MirrorService.getInstance(context()).resync()
            Empty
        }
        connection.handle(TestingProtocol.getSync) {
            if (DeviceManager.getInstance(context()).mirror.value == null) MirrorSyncState(true)
            else syncState(MirrorService.getInstance(context()).sync.value)
        }
        connection.handle(TestingProtocol.startRecording) {
            recorder().start()
            TestRecording(true, 0)
        }
        connection.handle(TestingProtocol.stopRecording) {
            val r = recorder()
            r.stop()
            RecordedTest(r.steps.value.size, r.yaml(appId()))
        }
        connection.handle(TestingProtocol.save) { p ->
            val r = recorder()
            when {
                p.name.isBlank() -> SavedTest(error = "Give the flow a name.")
                r.steps.value.isEmpty() -> SavedTest(error = "Nothing was recorded.")
                else -> runCatching { withContext(Dispatchers.IO) { r.save(p.name.trim()) } }.fold(
                    { file -> file?.let { SavedTest(it.path, warning = Flow(null, r.steps.value).warning) } ?: SavedTest(error = "Open a project first.") },
                    { SavedTest(error = it.message ?: "Could not save the flow.") },
                )
            }
        }
        connection.handle(TestingProtocol.run) { p ->
            val ctx = context()
            if (DeviceManager.getInstance(ctx).session.value == null) return@handle TestResult(false, emptyList(), "No device is running. Select one first.")
            val yaml = p.yaml ?: p.file?.let { f ->
                runCatching { withContext(Dispatchers.IO) { File(f).readText() } }.getOrNull()
                    ?: return@handle TestResult(false, emptyList(), "Could not read $f.")
            } ?: return@handle TestResult(false, emptyList(), "Give a file or the flow's YAML.")
            val r = recorder()
            val flow = FlowYaml.read(yaml)
            if (flow.steps.isEmpty()) return@handle TestResult(false, emptyList(), "The flow has no steps Dockside can play.")
            val name = p.file?.let { File(it).name } ?: "the flow"
            val result = r.run(flow) { events?.send(TestingProtocol.progress, TestProgress("Running $name: $it")) }
            TestResult(result.passed, result.log)
        }
        connection.handle(TestingProtocol.getState) { recorder().let { TestRecording(it.recording.value, it.steps.value.size) } }
        connection.handle(TestingProtocol.flowsDir) { FlowsDir(recorder().flowsDir()?.path) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun start(ctx: DocksideContext, events: EventHub) {
        this.events = events
        val r = FlowRecorder.getInstance(ctx)
        combine(r.recording, r.steps) { on, steps -> TestRecording(on, steps.size) }
            .distinctUntilChanged()
            .onEach { events.send(TestingProtocol.recording, it) }.launchIn(ctx.scope)
        // The mirror service starts with the first mirror (as the JetBrains device panel does): it connects to the
        // mirrored app and warms both up, so the first tap already goes by element.
        val devices = DeviceManager.getInstance(ctx)
        devices.mirror.filterNotNull().take(1)
            .flatMapLatest { MirrorService.getInstance(ctx).sync }
            .map(::syncState)
            .distinctUntilChanged()
            .onEach { events.send(TestingProtocol.sync, it) }.launchIn(ctx.scope)
    }

    private fun appId() = (AppRunner.getInstance(context()).state.value as? RunState.Launched)?.appId

    companion object {
        fun syncState(s: MirrorSync) = when (s) {
            is MirrorSync.OutOfSync -> MirrorSyncState(false, s.reason)
            else -> MirrorSyncState(true)
        }
    }
}
