package dev.dockside.router

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.str
import dev.dockside.core.host.docksideLog
import dev.dockside.host.dockside
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProject
import dev.dockside.project.RnProjectDetector
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

data class CurrentRoute(val display: String, val names: List<String>, val canGoBack: Boolean)

/** Shows the app's current route and navigates (Expo Router and React Navigation). */
@Service(Service.Level.PROJECT)
class RouterService(private val project: Project, private val scope: CoroutineScope) {
    private val _current = MutableStateFlow<CurrentRoute?>(null)
    val current: StateFlow<CurrentRoute?> = _current.asStateFlow()

    private val _routes = MutableStateFlow<List<String>>(emptyList())
    /** Known routes: Expo Router paths from the file system, or navigator route names. */
    val routes: StateFlow<List<String>> = _routes.asStateFlow()

    init {
        val bridge = RuntimeBridge.getInstance(project)
        scope.launch {
            bridge.messages.collect { message -> if (message.type == "route") update(message.payload) }
        }
        scope.launch {
            bridge.state.collect { state ->
                if (state is BridgeState.Connected) refresh() else _current.value = null
            }
        }
        // Expo Router's routes come from files: list them before the app runs, and again whenever
        // a file is added, removed or renamed in the routes folder.
        scope.launch { refreshFileRoutes() }
        project.messageBus.connect(scope).subscribe(
            com.intellij.openapi.vfs.VirtualFileManager.VFS_CHANGES,
            object : com.intellij.openapi.vfs.newvfs.BulkFileListener {
                override fun after(events: List<com.intellij.openapi.vfs.newvfs.events.VFileEvent>) {
                    val dir = app()?.let { ExpoRoutes.appDirectory(it.root) }?.path ?: return
                    val changed = events.any { e ->
                        (e is com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent || e is com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent ||
                            e is com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent ||
                            (e is com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent && e.propertyName == com.intellij.openapi.vfs.VirtualFile.PROP_NAME)) &&
                            e.path.startsWith(dir)
                    }
                    if (changed) scope.launch { refreshFileRoutes() }
                }
            },
        )
    }

    private fun refreshFileRoutes() {
        val routes = app()?.let { ExpoRoutes.appDirectory(it.root) }?.let { ExpoRoutes.scan(it) } ?: return
        _routes.value = routes
    }

    private fun app(): RnProject? = AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project.dockside)

    private fun isExpoRouter(app: RnProject?): Boolean = app != null && ExpoRoutes.appDirectory(app.root) != null

    fun refresh() {
        scope.launch {
            val app = app()
            val fileRoutes = app?.let { ExpoRoutes.appDirectory(it.root) }?.let { ExpoRoutes.scan(it) }
            val state = runCatching { RuntimeBridge.getInstance(project).call("routerState") }
                .onFailure { docksideLog().debug("routerState failed", it) }.getOrNull() as? JsonObject
            state?.get("current")?.let(::update)
            _routes.value = fileRoutes ?: (state?.get("routes") as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
        }
    }

    private fun update(payload: JsonElement) {
        val o = payload as? JsonObject ?: return
        val names = (o["names"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
        val canGoBack = runCatching { o["canGoBack"]?.jsonPrimitive?.boolean }.getOrNull() ?: false
        val display = if (isExpoRouter(app())) ExpoRoutes.pathFromRouteNames(names) else names.joinToString(" › ")
        _current.value = CurrentRoute(display, names, canGoBack)
    }

    /**
     * Opens a route: a full URL is opened as a deep link; with Expo Router a path such as
     * `/explore` is opened through the app's scheme; otherwise names separated by `›` or `/` are
     * navigated to directly.
     */
    fun open(target: String) {
        val text = target.trim()
        if (text.isEmpty()) return
        dev.dockside.timeline.TimelineService.getInstance(project).note(dev.dockside.timeline.Lane.ROUTE, "Open $text")
        scope.launch {
            val settings = DeviceSettingsService.getInstance(project)
            // The app's link scheme: from the running app, else from app.json.
            val scheme = AppRunner.getInstance(project).identity?.scheme ?: dev.dockside.settings.PushService.getInstance(project).scheme()
            // A launched app that is still connecting gets a moment: inside the app no deep link is needed.
            if ("://" !in text && AppRunner.getInstance(project).state.value is dev.dockside.project.RunState.Launched) {
                kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    while (RuntimeBridge.getInstance(project).state.value !is dev.dockside.runtime.BridgeState.Connected) kotlinx.coroutines.delay(250)
                }
            }
            try { when {
                "://" in text -> settings.openUrl(text)
                isExpoRouter(app()) && openInApp(text) -> Unit
                isExpoRouter(app()) && scheme != null -> settings.openUrl("$scheme://${text.trimStart('/')}")
                else -> {
                    val names = text.split('›', '/').map { it.trim() }.filter { it.isNotEmpty() }
                    RuntimeBridge.getInstance(project).call("routerNavigate", buildJsonObject {
                        put("names", buildJsonArray { names.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    })
                }
            } } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                docksideLog().info("Could not open $text", e)
                com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                    .createNotification("Could not open $text", e.message.orEmpty(), com.intellij.notification.NotificationType.WARNING)
                    .notify(project)
            }
        }
    }

    /** Expo Router navigation inside the app, without the confirmation iOS shows for deep links. */
    private suspend fun openInApp(path: String): Boolean = runCatching {
        RuntimeBridge.getInstance(project).call("routerOpenPath", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive("/" + path.trimStart('/'))) })
    }.getOrNull()?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true" } ?: false

    fun back() {
        scope.launch { runCatching { RuntimeBridge.getInstance(project).call("routerBack") } }
    }

    companion object {
        fun getInstance(project: Project): RouterService = project.service()
    }
}

/** Expo Router's file-based routes. */
object ExpoRoutes {
    private val extensions = setOf("tsx", "ts", "jsx", "js")

    fun appDirectory(root: File): File? =
        listOf("src/app", "app").map { File(root, it) }.firstOrNull { dir ->
            dir.isDirectory && dir.walkTopDown().maxDepth(2).any { it.nameWithoutExtension == "_layout" || it.nameWithoutExtension == "index" }
        }?.takeIf { File(root, "node_modules/expo-router").exists() || hasExpoRouterDependency(root) }

    private fun hasExpoRouterDependency(root: File): Boolean =
        File(root, "package.json").takeIf { it.isFile }?.readText()?.contains("\"expo-router\"") == true

    /** URL paths for every screen file, e.g. `app/(tabs)/explore.tsx` -> `/explore`. */
    fun scan(appDir: File): List<String> =
        appDir.walkTopDown()
            .filter { it.isFile && it.extension in extensions }
            .map { it.relativeTo(appDir).path.replace(File.separatorChar, '/').substringBeforeLast('.') }
            .filter { path -> path.split('/').none { it.startsWith("_") || it.startsWith("+") } && !path.endsWith(".d") }
            .map(::pathFromFile)
            .distinct()
            .sorted()
            .toList()

    fun pathFromFile(relative: String): String {
        val segments = relative.split('/').filter { !(it.startsWith("(") && it.endsWith(")")) }
        val path = segments.filter { it != "index" }.joinToString("/")
        return "/$path"
    }

    /** Route names of the focused screen, e.g. `["(tabs)", "explore"]` -> `/explore`. */
    fun pathFromRouteNames(names: List<String>): String {
        val segments = names.flatMap { it.split('/') }
            .filter { !(it.startsWith("(") && it.endsWith(")")) && it != "index" && it != "__root" && !it.startsWith("_") }
        return "/" + segments.joinToString("/")
    }
}
