package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.Applied
import dev.dockside.daemon.protocol.BaselineSaved
import dev.dockside.daemon.protocol.OpenPreview
import dev.dockside.daemon.protocol.Preview
import dev.dockside.daemon.protocol.PreviewComparison
import dev.dockside.daemon.protocol.PreviewComparisons
import dev.dockside.daemon.protocol.PreviewMatrix
import dev.dockside.daemon.protocol.PreviewProp
import dev.dockside.daemon.protocol.PreviewProps
import dev.dockside.daemon.protocol.PreviewProtocol
import dev.dockside.daemon.protocol.PreviewShown
import dev.dockside.daemon.protocol.PreviewTask
import dev.dockside.daemon.protocol.Previews
import dev.dockside.daemon.protocol.SourceLocation
import dev.dockside.daemon.protocol.TourPlan
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.preview.PreviewCapture
import dev.dockside.preview.PreviewResult
import dev.dockside.preview.PreviewService
import dev.dockside.preview.RegisteredPreview
import dev.dockside.preview.ScreenTour
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/**
 * Component previews and the Screen Tour (requests `preview.…`, `tour.…`; events `preview/open`, `preview/task`).
 * The matrix, the baselines and the tour are long: one runs at a time, `preview.stop` ends it, and the device is put back as it was.
 */
class PreviewDomain(private val context: () -> DocksideContext) : Domain {
    private fun previews() = PreviewService.getInstance(context())
    private fun capture() = PreviewCapture.getInstance(context())
    private fun tour() = ScreenTour.getInstance(context())

    private var events: EventHub? = null

    @Volatile
    private var task: Deferred<Result<Any?>>? = null

    @Volatile
    private var progress = PreviewTask()

    @Volatile
    private var lastResults = PreviewComparisons(emptyList())

    /** The previews of the last list, to find one by id. */
    @Volatile
    private var known: List<RegisteredPreview> = emptyList()

    /** Pictures for the extension to show (the matrix, the differences), kept while the daemon runs. */
    private val images: File by lazy {
        File(System.getProperty("java.io.tmpdir"), "dockside-previews-${ProcessHandle.current().pid()}").apply {
            mkdirs()
            deleteOnExit()
        }
    }
    private val imageCount = AtomicInteger()

    override fun register(connection: RpcConnection) {
        connection.handle(PreviewProtocol.list) {
            val all = runCatching { previews().list() }.getOrDefault(emptyList())
            known = all
            Previews(all.map(::of), if (all.isEmpty()) emptyReason() else null)
        }
        connection.handle(PreviewProtocol.showAt) { p -> shown(previews().showAt(p.file, p.line)) }
        connection.handle(PreviewProtocol.show) { p -> shown(previews().show(find(p.id))) }
        connection.handle(PreviewProtocol.close) {
            previews().close()
            Empty
        }
        connection.handle(PreviewProtocol.getOpen) { OpenPreview(previews().open.value?.let(::of)) }
        connection.handle(PreviewProtocol.props) { p ->
            PreviewProps(previews().props(find(p.id)).map { PreviewProp(it.name, it.type, it.editable, it.value, it.set, it.choices) })
        }
        connection.handle(PreviewProtocol.setProps) { p ->
            Applied(runCatching { previews().setProps(find(p.id), p.values) }.getOrDefault(false))
        }
        connection.handle(PreviewProtocol.matrix) { p ->
            val preview = find(p.id)
            val shots = long("Preview Matrix") { report -> capture().matrix(preview, report) }
                ?: return@handle PreviewMatrix(stopped = true)
            if (shots.isEmpty()) return@handle PreviewMatrix()
            PreviewMatrix(save(capture().grid(shots), "matrix"), shots.map { it.label })
        }
        connection.handle(PreviewProtocol.saveBaseline) { p ->
            val only = p.ids?.toSet()
            val saved = long("Save Baseline") { report -> capture().saveBaseline({ only == null || it.id in only }, report) }
            BaselineSaved(saved ?: 0, capture().baselineDir()?.path, stopped = saved == null)
        }
        connection.handle(PreviewProtocol.compare) { p ->
            val only = p.ids?.toSet()
            val chosen = runCatching { previews().list() }.getOrDefault(emptyList()).filter { only == null || it.id in only }
            val compared = long("Compare with Baseline") { report -> capture().compare({ only == null || it.id in only }, report) }
            val results = compared.orEmpty().mapIndexed { i, c ->
                // In the order captured: the same as the list, unless the app registered others meanwhile.
                val id = chosen.getOrNull(i)?.takeIf { it.title == c.preview }?.id ?: chosen.firstOrNull { it.title == c.preview }?.id
                PreviewComparison(c.preview, c.changedShare, c.changed, c.baselineMissing, c.problem, c.diff?.let { save(it, "diff") }, id)
            }.sortedByDescending { it.changedShare }
            PreviewComparisons(results, stopped = compared == null).also { lastResults = it }
        }
        connection.handle(PreviewProtocol.tourPlan) {
            val (routes, skipped) = tour().plan()
            TourPlan(routes, skipped)
        }
        // A tour's result is stored before its task ends: the page reads it when the task-end event comes.
        connection.handle(PreviewProtocol.tourSaveBaseline) {
            noRoutes()?.let { return@handle it }
            long("Screen Tour", stopped = ::tourStopped) { report ->
                val stops = tour().saveBaseline(report)
                val problems = stops.filter { it.problem != null }.map { PreviewComparison(it.label, 1.0, true, problem = it.problem) }
                val skipped = tour().plan().second
                val note = "Saved ${stops.count { it.image != null }} pictures of ${stops.map { it.route }.distinct().size} routes in ${tour().baselineDir()?.path}" +
                    (if (skipped.isNotEmpty()) "; left out (they take parameters): ${skipped.joinToString()}" else "") +
                    (ScreenTour.redirectSummary(stops.mapNotNull { it.problem })?.let { ". $it" } ?: "")
                PreviewComparisons(problems, kind = "screens", note = note).also { lastResults = it }
            } ?: lastResults
        }
        connection.handle(PreviewProtocol.tourCompare) {
            noRoutes()?.let { return@handle it }
            long("Screen Tour", stopped = ::tourStopped) { report ->
                val compared = tour().compare(report)
                val results = compared.map { c -> PreviewComparison(c.preview, c.changedShare, c.changed, c.baselineMissing, c.problem, c.diff?.takeIf { c.changed }?.let { save(it, "tour") }) }
                    .sortedByDescending { it.changedShare }
                val redirected = ScreenTour.redirectSummary(compared.mapNotNull { it.problem })
                val note = "${compared.count { it.changed }} of ${compared.size} screens changed (open one to see what changed)" + (redirected?.let { ". $it" } ?: "")
                PreviewComparisons(results, kind = "screens", note = note).also { lastResults = it }
            } ?: lastResults
        }
        connection.handle(PreviewProtocol.results) { lastResults }
        connection.handle(PreviewProtocol.getTask) { progress }
        connection.handle(PreviewProtocol.stop) {
            task?.cancel()
            Empty
        }
    }

    /**
     * Runs [block] as the one long task, reporting its progress; null when it was stopped ([stopped] runs first). The block runs in the
     * project's scope, so a request that goes away does not leave the device half changed.
     */
    private suspend fun <T> long(name: String, stopped: () -> Unit = {}, block: suspend (report: (String) -> Unit) -> T): T? {
        val ctx = context()
        val job = synchronized(this) {
            if (task?.isActive == true) throw RpcException(RpcErrors.INVALID_REQUEST, "${progress.task ?: "A capture"} is running: stop it first.")
            ctx.scope.async { runCatching { block { text -> report(name, text) } } }.also { task = it }
        }
        report(name, "Starting…")
        try {
            job.join()
        } finally {
            // Before the task-end event, which the page answers by reading the results.
            if (job.isCancelled) stopped()
            report(null, null)
        }
        if (job.isCancelled) return null
        @Suppress("UNCHECKED_CAST")
        return job.await().getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException) return null
            throw RpcException(RpcErrors.INTERNAL_ERROR, "$name failed: ${e.message ?: e.javaClass.simpleName}")
        } as T
    }

    private fun tourStopped() {
        lastResults = PreviewComparisons(emptyList(), stopped = true, kind = "screens")
    }

    /** Nothing to visit: the app is not running, or it reports no Expo Router routes (the device is left alone). */
    private fun noRoutes(): PreviewComparisons? {
        if (tour().plan().first.isNotEmpty()) return null
        val running = RuntimeBridge.getInstance(context()).state.value is BridgeState.Connected
        val note = if (running) "The app reports no routes to visit: the Screen Tour needs Expo Router (routes with parameters are left out)."
        else "Run the app first: the Screen Tour visits the routes of the running app."
        return PreviewComparisons(emptyList(), kind = "screens", note = note).also { lastResults = it }
    }

    private fun report(name: String?, text: String?) {
        progress = PreviewTask(name, text)
        events?.send(PreviewProtocol.task, progress)
    }

    private fun save(image: BufferedImage, kind: String): String {
        val file = File(images, "$kind-${imageCount.incrementAndGet()}.png")
        ImageIO.write(image, "png", file)
        file.deleteOnExit()
        return file.path
    }

    private suspend fun find(id: String): RegisteredPreview {
        known.firstOrNull { it.id == id }?.let { return it }
        previews().open.value?.takeIf { it.id == id }?.let { return it }
        val all = runCatching { previews().list() }.getOrDefault(emptyList())
        known = all
        return all.firstOrNull { it.id == id }
            ?: throw RpcException(RpcErrors.INVALID_PARAMS, "This preview is no longer registered in the app: refresh the list.")
    }

    private fun shown(result: PreviewResult) = when (result) {
        PreviewResult.Shown -> PreviewShown(true)
        is PreviewResult.Failed -> PreviewShown(false, result.message)
    }

    /** Why the list is empty: the app is not running, or it registers no previews (and how to add one). */
    private fun emptyReason(): String {
        val ctx = context()
        if (RuntimeBridge.getInstance(ctx).state.value !is BridgeState.Connected) return "The app is not running: run it, then refresh."
        val root = (AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx))?.root
        val installed = root != null && File(root, "node_modules/dockside-preview").exists()
        return if (installed) "The app registers no previews: call preview(<MyComponent />) in a component's file, then refresh."
        else "This app has no previews yet: add the dockside-preview package and call preview(<MyComponent />) in a component's file, then refresh."
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        this.events = events
        PreviewService.getInstance(ctx).open.onEach { events.send(PreviewProtocol.open, OpenPreview(it?.let(::of))) }.launchIn(ctx.scope)
    }

    private companion object {
        fun of(p: RegisteredPreview) = Preview(p.id, p.title, p.location?.let { SourceLocation(it.file, it.line, it.column) })
    }
}
