package dev.dockside.release

import dev.dockside.bundle.BundleAnalyzer
import dev.dockside.cdp.Scripts
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.network.NetworkService
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.storage.StorageService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI

/** The Release tab's checks (store, security) and app size reports, for the panel and MCP. */
class ReleaseService(private val ctx: DocksideContext) {
    data class Checks(val findings: List<Finding>, val notes: List<String> = emptyList())

    private val _store = MutableStateFlow<Checks?>(null)
    val store: StateFlow<Checks?> = _store.asStateFlow()
    private val _security = MutableStateFlow<Checks?>(null)
    val security: StateFlow<Checks?> = _security.asStateFlow()
    private val _size = MutableStateFlow<SizeResult?>(null)
    val size: StateFlow<SizeResult?> = _size.asStateFlow()
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    fun root(): File? = (AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx))?.root

    suspend fun storeChecks(): Checks? {
        val root = root() ?: return null
        // Only the iOS checks use it, and asking Xcode starts a process.
        val xcode = if (withContext(Dispatchers.IO) { AppFiles(root).hasIos }) SceneLifecycle.xcodeMajor() else null
        return Checks(withContext(Dispatchers.IO) { StoreChecks.check(root, xcode) }).also { _store.value = it }
    }

    /**
     * The project's files, then, when the app runs, its production bundle (built by Metro), its
     * storage and the traffic the Network tab recorded.
     */
    suspend fun securityChecks(): Checks? {
        val root = root() ?: return null
        val findings = withContext(Dispatchers.IO) { SecurityChecks.projectChecks(root) }.toMutableList()
        val notes = mutableListOf<String>()
        val client = RuntimeBridge.getInstance(ctx).client
        if (client == null) {
            notes += "The app is not running: run it to also check its production bundle, its storage and its traffic."
        } else {
            val running = Scripts.bundleUrl(client)
            if (running != null) {
                _status.value = "Building the production bundle…"
                runCatching {
                    withContext(Dispatchers.IO) {
                        val url = BundleAnalyzer.productionUrl(running)
                        val bundle = BundleAnalyzer.fetch(url)
                        val map = runCatching { BundleAnalyzer.fetch(BundleAnalyzer.mapUrl(url, bundle)) }.getOrNull()
                        SecurityChecks.bundleSecrets(bundle, map, root)
                    }
                }.onSuccess { findings += it }.onFailure { notes += "The production bundle could not be built: ${it.message}"; docksideLog().info(it) }
            }
            _status.value = "Reading the app's storage…"
            runCatching { StorageService.getInstance(ctx).list() }.getOrNull()?.let { findings += SecurityChecks.storage(it) }
                ?: run { notes += "The app's storage could not be read." }
            val hosts = setOfNotNull(running?.let { runCatching { URI(it).host }.getOrNull() })
            findings += SecurityChecks.traffic(NetworkService.getInstance(ctx).all(), hosts)
            _status.value = null
        }
        // A secret found in the code and again in the bundle is listed once, as shipped.
        val shipped = findings.filter { it.title.endsWith("in the JavaScript bundle") && it.file != null }.map { it.file!!.canonicalPath to it.line }.toSet()
        val unique = findings.filterNot { f -> f.area == "Secrets" && !f.title.contains("JavaScript bundle") && f.file != null && (f.file.canonicalPath to f.line) in shipped }
        return Checks(unique.sortedForDisplay(), notes).also { _security.value = it }
    }

    /* App size ------------------------------------------------------------------------------- */

    @Serializable
    data class Snapshot(val file: String, val time: Long, val compressed: Long, val raw: Long, val categories: Map<String, Long>)

    data class SizeResult(val report: AppSize.Report, val previous: Snapshot?)

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private fun historyFile(root: File, android: Boolean) = File(root, ".dockside/size/${if (android) "android" else "ios"}.json")

    /** Analyzes [file], compares it with the platform's previous report, and keeps this one. */
    suspend fun analyzeSize(file: File): SizeResult = withContext(Dispatchers.IO) {
        _status.value = "Reading ${file.name}…"
        try {
            val report = AppSize.analyze(file)
            val root = root()
            val history = root?.let { historyFile(it, report.kind.android) }
            // The last reports of other builds (analyzing the same build again compares with the one before it).
            val snapshots = history?.takeIf { it.isFile }?.let { runCatching { json.decodeFromString<List<Snapshot>>(it.readText()) }.getOrNull() }.orEmpty()
            val current = Snapshot(file.canonicalPath, file.lastModified(), report.compressed, report.raw, report.categories.associate { c -> c.name to c.compressed })
            val previous = snapshots.lastOrNull { it.file != current.file || it.time != current.time }
            history?.let {
                it.parentFile.mkdirs()
                val kept = (snapshots.filter { s -> s.file != current.file || s.time != current.time } + current).takeLast(10)
                it.writeText(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(Snapshot.serializer()), kept))
            }
            SizeResult(report, previous).also { _size.value = it }
        } finally {
            _status.value = null
        }
    }

    fun builds(): List<File> = root()?.let { AppSize.findBuilds(it) }.orEmpty()

    companion object : ServiceKey<ReleaseService>(::ReleaseService) {
    }
}
