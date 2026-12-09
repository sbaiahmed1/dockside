package dev.dockside.router

import dev.dockside.cdp.str
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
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
class RouterService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    private val _current = MutableStateFlow<CurrentRoute?>(null)
    val current: StateFlow<CurrentRoute?> = _current.asStateFlow()

    private val _routes = MutableStateFlow<List<String>>(emptyList())
    /** Known routes: Expo Router paths from the file system, or navigator route names. */
    val routes: StateFlow<List<String>> = _routes.asStateFlow()

    init {
        val bridge = RuntimeBridge.getInstance(ctx)
        scope.launch {
            bridge.messages.collect { message ->
                when (message.type) {
                    "route" -> update(message.payload)
                    // A reload keeps the connection, so the state above does not change: the new JS says "ready".
                    "ready" -> scope.launch { refreshWhenMounted() }
                }
            }
        }
        scope.launch {
            bridge.state.collect { state ->
                if (state is BridgeState.Connected) refresh() else _current.value = null
            }
        }
        // Expo Router's routes come from files: list them before the app runs, and again whenever
        // a file is added, removed or renamed in the routes folder.
        scope.launch { refreshFileRoutes() }
        ctx.files.watchNames(scope, { app()?.let { ExpoRoutes.appDirectory(it.root) } }) { scope.launch { refreshFileRoutes() } }
    }

    private fun refreshFileRoutes() {
        val routes = routesDirectory()?.let { ExpoRoutes.scan(it) } ?: return
        _routes.value = routes
    }

    /** Expo Router's routes folder of the app (`src/app` or `app`), or null when the app does not use Expo Router. */
    fun routesDirectory(): File? = app()?.let { ExpoRoutes.appDirectory(it.root) }

    /** Lists Expo Router's routes again from the files, for an editor that watches the folder itself. */
    fun refreshRoutes(): List<String> {
        refreshFileRoutes()
        return routes.value
    }

    private fun app(): RnProject? = AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx)

    private fun isExpoRouter(app: RnProject?): Boolean = app != null && ExpoRoutes.appDirectory(app.root) != null

    fun refresh() {
        scope.launch {
            val app = app()
            val fileRoutes = app?.let { ExpoRoutes.appDirectory(it.root) }?.let { ExpoRoutes.scan(it) }
            val state = runCatching { RuntimeBridge.getInstance(ctx).call("routerState") }
                .onFailure { docksideLog().debug("routerState failed", it) }.getOrNull() as? JsonObject
            state?.get("current")?.let(::update)
            _routes.value = fileRoutes ?: (state?.get("routes") as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
        }
    }

    /**
     * Reads the route once the app's navigation is mounted: the runtime says "ready" before it is, and it starts
     * reporting route changes from the first `routerState`.
     */
    private suspend fun refreshWhenMounted() {
        repeat(40) {
            val state = runCatching { RuntimeBridge.getInstance(ctx).call("routerState") }.getOrNull() as? JsonObject
            val current = state?.get("current") as? JsonObject
            if (current != null) {
                update(current)
                return
            }
            kotlinx.coroutines.delay(250)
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
        dev.dockside.timeline.TimelineService.getInstance(ctx).note(dev.dockside.timeline.Lane.ROUTE, "Open $text")
        scope.launch {
            val settings = DeviceSettingsService.getInstance(ctx)
            // The app's link scheme: from the running app, else from app.json.
            val scheme = AppRunner.getInstance(ctx).identity?.scheme ?: dev.dockside.settings.PushService.getInstance(ctx).scheme()
            // A launched app that is still connecting gets a moment: inside the app no deep link is needed.
            if ("://" !in text && AppRunner.getInstance(ctx).state.value is dev.dockside.project.RunState.Launched) {
                kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    while (RuntimeBridge.getInstance(ctx).state.value !is dev.dockside.runtime.BridgeState.Connected) kotlinx.coroutines.delay(250)
                }
            }
            try { when {
                "://" in text -> settings.openUrl(text)
                isExpoRouter(app()) && openInApp(text) -> Unit
                isExpoRouter(app()) && scheme != null -> settings.openUrl("$scheme://${text.trimStart('/')}")
                else -> {
                    val names = text.split('›', '/').map { it.trim() }.filter { it.isNotEmpty() }
                    RuntimeBridge.getInstance(ctx).call("routerNavigate", buildJsonObject {
                        put("names", buildJsonArray { names.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    })
                }
            } } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                docksideLog().info("Could not open $text", e)
                ctx.notifier.notify("Could not open $text", e.message.orEmpty(), dev.dockside.core.host.NoticeLevel.WARNING)
            }
        }
    }

    /** Expo Router navigation inside the app, without the confirmation iOS shows for deep links. */
    private suspend fun openInApp(path: String): Boolean = runCatching {
        RuntimeBridge.getInstance(ctx).call("routerOpenPath", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive("/" + path.trimStart('/'))) })
    }.getOrNull()?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true" } ?: false

    fun back() {
        scope.launch { runCatching { RuntimeBridge.getInstance(ctx).call("routerBack") } }
    }

    companion object : ServiceKey<RouterService>(::RouterService) {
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
