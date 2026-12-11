package dev.dockside.daemon

import dev.dockside.DataFolderMigration
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.NodeLocator
import dev.dockside.core.host.Os
import dev.dockside.core.host.docksideLogger
import dev.dockside.core.settings.InMemorySettingsStore
import dev.dockside.core.settings.ProjectSettings
import dev.dockside.daemon.domains.A11yDomain
import dev.dockside.daemon.domains.AnimationDomain
import dev.dockside.daemon.domains.CpuDomain
import dev.dockside.daemon.domains.PerfDomain
import dev.dockside.daemon.domains.StateDomain
import dev.dockside.daemon.domains.StorageDomain
import dev.dockside.daemon.domains.AppToolsDomain
import dev.dockside.daemon.domains.RecordingDomain
import dev.dockside.daemon.domains.TestingDomain
import dev.dockside.daemon.domains.BundleDomain
import dev.dockside.daemon.domains.EasDomain
import dev.dockside.daemon.domains.ArchDomain
import dev.dockside.daemon.domains.PushDomain
import dev.dockside.daemon.domains.McpDomain
import dev.dockside.core.mcp.McpHost
import dev.dockside.core.mcp.McpInstanceFile
import dev.dockside.core.mcp.McpProject
import dev.dockside.daemon.domains.HealthDomain
import dev.dockside.daemon.domains.L10nDomain
import dev.dockside.daemon.domains.ReleaseDomain
import dev.dockside.daemon.domains.TimelineDomain
import dev.dockside.daemon.domains.DesignDomain
import dev.dockside.daemon.domains.DebuggerDomain
import dev.dockside.daemon.domains.DeviceDomain
import dev.dockside.daemon.editor.ClientDebugger
import dev.dockside.daemon.editor.ClientCodeModel
import dev.dockside.daemon.editor.ClientEditorCalls
import dev.dockside.daemon.editor.ClientEditors
import dev.dockside.daemon.editor.ClientNotifier
import dev.dockside.daemon.editor.ClientSecrets
import dev.dockside.daemon.editor.ClientUi
import dev.dockside.daemon.domains.Domain
import dev.dockside.daemon.domains.FlavorDomain
import dev.dockside.daemon.domains.LogDomain
import dev.dockside.daemon.domains.NetworkDomain
import dev.dockside.daemon.domains.CrashDomain
import dev.dockside.daemon.domains.RouterDomain
import dev.dockside.daemon.domains.InspectorDomain
import dev.dockside.daemon.domains.ComponentsDomain
import dev.dockside.daemon.domains.PreviewDomain
import dev.dockside.daemon.domains.StyleDomain
import dev.dockside.daemon.domains.DeviceSettingsDomain
import dev.dockside.daemon.domains.RunDomain
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.frames.FrameServer
import dev.dockside.daemon.frames.Slot
import dev.dockside.daemon.protocol.DaemonMethods
import dev.dockside.daemon.protocol.FrameSocket
import dev.dockside.daemon.protocol.EventsProtocol
import dev.dockside.daemon.protocol.HelloParams
import dev.dockside.daemon.protocol.HelloResult
import dev.dockside.daemon.protocol.PROTOCOL_VERSION
import dev.dockside.daemon.protocol.SettingsParams
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.device.DeviceManager
import dev.dockside.device.JpegFrames
import dev.dockside.device.android.AndroidSdk
import dev.dockside.runtime.RuntimeSockets
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One daemon serving one VS Code window's app: the handshake, the project context it builds, and the end of
 * the process (docs/vscode/foundations/daemon-protocol.md, "Handshake and versioning").
 */
class Daemon(
    private val connection: RpcConnection,
    private val options: DaemonOptions,
    private val scope: CoroutineScope,
    private val exit: (Int) -> Unit,
) {
    private val log = docksideLogger<Daemon>()
    private val stopped = AtomicBoolean()

    /** The project, once `daemon.hello` has built it. */
    @Volatile
    var context: DocksideContext? = null

    /** `dockside.node.path`: the Node interpreter to run the project's CLIs with; empty = the first `node` on PATH. */
    @Volatile
    private var nodePath: String = ""
        private set

    /** The MCP endpoint for agents, once `daemon.hello` has built the project; null if it could not start. */
    @Volatile
    private var mcp: McpHost? = null

    private val events = EventHub(connection)
    private val editorCalls = ClientEditorCalls(connection)

    /** The webview's device screens; open from the start so daemon.hello can give its port. */
    private val frames = FrameServer(
        scope,
        sessions = { slot ->
            val ctx = context ?: return@FrameServer flowOf(null)
            val devices = DeviceManager.getInstance(ctx)
            if (slot == Slot.MAIN) devices.session else devices.mirror
        },
        input = { slot, action ->
            // The main device only: the mirror follows touches by element (DeviceDomain.touched).
            context?.let { DeviceManager.getInstance(it) }?.let { if (slot == Slot.MAIN) it.input(mirror = false, action = action) else it.mirrorInput(action) }
        },
        setViewport = { w, h -> context?.let { DeviceManager.getInstance(it).setViewport(w, h) } },
        onTouch = { slot, event -> if (slot == Slot.MAIN) context?.let { DeviceDomain.touched(it, event) } },
    )
    private val domains: List<Domain> = listOf(DeviceDomain(::requireContext) { frames.setPanelVisible(it) }, LogDomain(::requireContext), RunDomain(::requireContext), FlavorDomain(::requireContext), DebuggerDomain(::requireContext), NetworkDomain(::requireContext), CrashDomain(::requireContext), RouterDomain(::requireContext), DeviceSettingsDomain(::requireContext), InspectorDomain(::requireContext), ComponentsDomain(::requireContext), StyleDomain(::requireContext), PreviewDomain(::requireContext), A11yDomain(::requireContext), DesignDomain(::requireContext), AnimationDomain(::requireContext), TimelineDomain(::requireContext), CpuDomain(::requireContext), PerfDomain(::requireContext), StateDomain(::requireContext), StorageDomain(::requireContext), AppToolsDomain(::requireContext), RecordingDomain(::requireContext), TestingDomain(::requireContext), ReleaseDomain(::requireContext), BundleDomain(::requireContext), L10nDomain(::requireContext), EasDomain(::requireContext), HealthDomain(::requireContext), ArchDomain(::requireContext), PushDomain(::requireContext), McpDomain(::requireContext) { mcp })

    init {
        // The iOS simulator's JPEG frames go to the webview as they came.
        JpegFrames.keepEncoded = true
        connection.handle(DaemonMethods.hello, after = { startEvents() }, handler = ::hello)
        connection.handle(EventsProtocol.subscribe) {
            events.subscribe(it.topics)
            Empty
        }
        connection.handle(EventsProtocol.unsubscribe) {
            events.unsubscribe(it.topics)
            Empty
        }
        domains.forEach { it.register(connection) }
        connection.handle(DaemonMethods.updateSettings) {
            it.settings.applyTo(requireContext().settings.state)
            it.settings.nodePath?.let { path -> nodePath = path }
            Empty
        }
        connection.handle(DaemonMethods.getSettings) { SettingsParams.of(requireContext().settings.state, nodePath) }
        connection.handle(DaemonMethods.shutdown) {
            // Answered first; the process ends right after.
            scope.launch {
                delay(100)
                stop(0)
            }
            Empty
        }
    }

    /** The context, or the error a request sent before `daemon.hello` gets. */
    fun requireContext(): DocksideContext =
        context ?: throw RpcException(RpcErrors.INVALID_REQUEST, "Send daemon.hello first.")

    private suspend fun hello(params: HelloParams): HelloResult {
        if (params.protocol != PROTOCOL_VERSION) {
            scope.launch {
                delay(100)
                stop(EXIT_PROTOCOL_MISMATCH)
            }
            val newer = if (params.protocol > PROTOCOL_VERSION) "the daemon" else "the extension"
            throw RpcException(
                RpcErrors.PROTOCOL_MISMATCH,
                "The extension speaks protocol ${params.protocol} and the daemon $PROTOCOL_VERSION: update $newer.",
                buildJsonObject { put("daemonProtocol", PROTOCOL_VERSION) },
            )
        }
        if (context != null) throw RpcException(RpcErrors.INVALID_REQUEST, "daemon.hello was already sent.")
        val root = (params.root?.let(::File) ?: options.root)?.absoluteFile
            ?: throw RpcException(RpcErrors.INVALID_PARAMS, "No app folder: give root in daemon.hello or --root.")
        if (!root.isDirectory) throw RpcException(RpcErrors.INVALID_PARAMS, "$root is not a folder.")
        // The plugin was called Tandem: its project data folder `.tandem` becomes `.dockside`, as in WebStorm.
        if (runCatching { DataFolderMigration.migrate(root) }.getOrDefault(false)) log.info("Renamed .tandem to .dockside in $root")
        val key = projectKey(root)
        nodePath = params.settings.nodePath.orEmpty()
        val ctx = DocksideContext(
            name = root.name,
            root = root,
            kv = FileKeyValueStore(projectState(options, key)),
            secrets = ClientSecrets(editorCalls, scope),
            code = ClientCodeModel(editorCalls),
            editors = ClientEditors(editorCalls),
            notifier = ClientNotifier(editorCalls, scope),
            ui = ClientUi(editorCalls, scope),
            debugger = ClientDebugger(editorCalls, root, scope),
            key = key,
            // VS Code's settings are in the current format: no migration (version 1 took metroPort as the automatic port).
            settings = InMemorySettingsStore(params.settings.applyTo(ProjectSettings().apply { settingsVersion = 2 })),
            // Read at each use, so a change of dockside.node.path applies without a restart (empty: PATH).
            node = object : NodeLocator { override fun configuredNode() = nodePath.takeIf { it.isNotBlank() } },
            // Its own child of the daemon's scope: closing the project leaves the connection running.
            scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + CoroutineName("Dockside ${root.name}")),
        )
        context = ctx
        log.info("Serving ${root.path} to ${params.client.name} ${params.client.version}")
        startMcp(ctx)
        val devices = DeviceManager.getInstance(ctx)
        devices.refresh().join()
        return HelloResult(
            protocol = PROTOCOL_VERSION,
            daemonVersion = VERSION,
            capabilities = buildList {
                if (Os.isMac) {
                    add("ios")
                    add("physicalIphone")
                }
                if (AndroidSdk.locate() != null) add("android")
                if (mcp != null) add("mcp")
            },
            frames = FrameSocket(frames.port, frames.key),
            runtimePort = runCatching { RuntimeSockets.getInstance().port }.getOrNull(),
            mcpPort = mcp?.port,
            problems = devices.problems.value,
        )
    }

    /**
     * Dockside's MCP endpoint for agents, with the instance file `dockside-mcp` finds it by (`ide` "vscode").
     * Without it the rest of the daemon works on.
     */
    private fun startMcp(ctx: DocksideContext) {
        runCatching {
            McpHost(
                ide = "vscode",
                version = VERSION,
                projects = { listOfNotNull(context).map { McpProject(it.name, (it.root ?: options.root)!!.path, it) } },
                port = options.mcpPort,
                instance = McpInstanceFile(File(options.instancesDir, "${ProcessHandle.current().pid()}.json")),
            ).also { it.update() }
        }.onSuccess { mcp = it; log.info("MCP endpoint on port ${it.port} for ${ctx.name}") }
            .onFailure { log.warn("The MCP endpoint could not start", it) }
    }

    /** The domains' events start after the hello answer, so the client always sees it first. */
    private fun startEvents() {
        val ctx = context ?: return
        // One domain that cannot start must not keep the others' events from starting.
        domains.forEach { domain ->
            runCatching { domain.start(ctx, events) }.onFailure {
                log.warn("${domain::class.simpleName} could not start its events", it)
            }
        }
    }

    /** Closes the project (Metro, helpers, sessions) and the process-wide parts, then ends the process. */
    fun stop(code: Int) {
        if (!stopped.compareAndSet(false, true)) return
        log.info("Stopping")
        runCatching { frames.close() }
        runCatching { mcp?.stop() }
        runCatching { context?.close() }.onFailure { log.warn("Closing the project failed", it) }
        DaemonHost.runShutdownActions()
        exit(code)
    }

    companion object {
        const val EXIT_PROTOCOL_MISMATCH = 3

        val VERSION: String = Daemon::class.java.`package`?.implementationVersion ?: "dev"

        /** A stable name for a project's own files: its folder name and a hash of its path, like IntelliJ's location hash. */
        /** A project's stored state, kept between runs. */
        fun projectState(options: DaemonOptions, key: String) = File(options.dataDir, "projects/$key/state.json")

        fun projectKey(root: File): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(root.absolutePath.toByteArray())
                .take(4).joinToString("") { "%02x".format(it) }
            return root.name.replace(Regex("[^A-Za-z0-9._-]"), "_") + "-" + hash
        }
    }
}
