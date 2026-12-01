package dev.dockside.cdp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets extra debuggers (the IDE's JavaScript debugger) share the plugin's single connection to the
 * app. It serves DevTools discovery for one target and forwards each frontend's commands upstream
 * with remapped ids; responses go back to their sender and events to every frontend.
 */
class CdpProxy(private val upstream: CdpClient, private val title: String, private val appUrl: String) : AutoCloseable {
    private class Pending(val connection: MiniWebSocketServer.Connection, val originalId: Int, val method: String? = null)

    private val pending = ConcurrentHashMap<Int, Pending>()
    private val frontends = java.util.concurrent.CopyOnWriteArrayList<MiniWebSocketServer.Connection>()

    /** Commands that would switch off domains the plugin itself relies on are answered locally. */
    private val swallowed = setOf("Runtime.disable", "Log.disable", "Network.disable", "Page.disable")

    /** Pause events forwarded to frontends, for diagnostics. */
    val pausedEvents = java.util.concurrent.atomic.AtomicInteger()

    /** Recent frontend commands, for diagnostics. */
    val recentCommands: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())

    private val server = MiniWebSocketServer(::http) { connection ->
        com.intellij.openapi.diagnostic.logger<CdpProxy>().info("Debugger frontend connected to ${connection.path} on proxy :$port")
        frontends += connection
        connection.onMessage = { text -> fromFrontend(connection, text) }
        connection.onClose = { frontends.remove(connection) }
    }

    val port: Int get() = server.port
    val webSocketUrl: String get() = "ws://127.0.0.1:$port/devtools/page/$PAGE_ID"

    init {
        upstream.rawListener = ::fromUpstream
    }

    private fun http(path: String): Pair<Int, String>? = when (path.substringBefore('?').trimEnd('/').also {
        com.intellij.openapi.diagnostic.logger<CdpProxy>().info("Debugger discovery request on proxy :$port: $path")
    }) {
        "/json", "/json/list" -> 200 to buildJsonArray {
            add(buildJsonObject {
                put("id", PAGE_ID)
                put("type", "page")
                put("title", title)
                put("description", "React Native (Dockside)")
                put("url", appUrl)
                put("webSocketDebuggerUrl", webSocketUrl)
                put("devtoolsFrontendUrl", "devtools://devtools/bundled/js_app.html?ws=127.0.0.1:$port/devtools/page/$PAGE_ID")
            })
        }.toString()
        "/json/version" -> 200 to buildJsonObject {
            put("Browser", "Dockside/React Native")
            put("Protocol-Version", "1.3")
        }.toString()
        else -> null
    }

    private fun fromFrontend(connection: MiniWebSocketServer.Connection, text: String) {
        val message = runCatching { CdpClient.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val id = message["id"]?.jsonPrimitive?.int ?: return
        val method = message["method"].str()
        recentCommands += if (method == "Debugger.setPauseOnExceptions" || method == "Debugger.resume" || method == "Debugger.setBlackboxPatterns" || method == "Debugger.setSkipAllPauses" || method == "Debugger.setBreakpointByUrl" || method == "Debugger.setBreakpoint") "$method ${message["params"] ?: ""}" else method.orEmpty()
        synchronized(recentCommands) { while (recentCommands.size > 200) recentCommands.removeAt(0) }
        if (method in swallowed) {
            connection.send(buildJsonObject { put("id", id); put("result", JsonObject(emptyMap())) }.toString())
            return
        }
        var forwarded = message
        if (method == "Debugger.setBlackboxPatterns") forwarded = withoutBundlePatterns(message)
        if (method == "Debugger.setBreakpointByUrl") {
            forwarded = withExactUrl(message) ?: run {
                // Hermes rejects urlRegex; with no loaded script matching, answer like a pending breakpoint.
                connection.send(buildJsonObject {
                    put("id", id)
                    put("result", buildJsonObject {
                        put("breakpointId", "dockside-unresolved-${upstream.allocateId()}")
                        put("locations", kotlinx.serialization.json.JsonArray(emptyList()))
                    })
                }.toString())
                return
            }
        }
        val upstreamId = upstream.allocateId()
        pending[upstreamId] = Pending(connection, id, method)
        val rewritten = JsonObject(forwarded + ("id" to JsonPrimitive(upstreamId)))
        runCatching { upstream.sendRaw(rewritten.toString()) }.onFailure {
            pending.remove(upstreamId)
            connection.send(buildJsonObject {
                put("id", id)
                put("error", buildJsonObject { put("code", -32000); put("message", "App disconnected") })
            }.toString())
        }
    }

    /**
     * Debuggers blackbox `node_modules` by URL, but the runtime applies patterns to the bundle's URL,
     * and Expo serves the whole app from `/node_modules/expo-router/entry.bundle`: such a pattern
     * would blackbox the entire app (no pausing on exceptions). Patterns matching a bundle are dropped.
     */
    private fun withoutBundlePatterns(message: JsonObject): JsonObject {
        val params = message["params"] as? JsonObject ?: return message
        val patterns = (params["patterns"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.str() } ?: return message
        val kept = patterns.filterNot { pattern -> matchesBundle(pattern) }
        val newParams = JsonObject(params + ("patterns" to kotlinx.serialization.json.JsonArray(kept.map(::JsonPrimitive))))
        return JsonObject(message + ("params" to newParams))
    }

    private fun matchesBundle(pattern: String): Boolean {
        val regex = runCatching { Regex(pattern) }.getOrNull() ?: return false
        return bundleUrls().any { regex.containsMatchIn(it) }
    }

    /** The app's bundle URL plus typical Expo / React Native bundle URLs. */
    private fun bundleUrls(): List<String> = listOf(
        appUrl,
        "http://localhost:8081/node_modules/expo-router/entry.bundle?platform=ios&dev=true",
        "http://localhost:8081/node_modules/expo/AppEntry.bundle?platform=android&dev=true",
        "http://localhost:8081/index.bundle?platform=ios&dev=true",
    ) + knownBundles

    /** Script URLs reported by the app (`Debugger.scriptParsed`) that look like bundles. */
    private val knownBundles = java.util.concurrent.CopyOnWriteArraySet<String>()

    /** Every script URL the app reported, for resolving `urlRegex` breakpoints. */
    private val scriptUrls = java.util.concurrent.CopyOnWriteArraySet<String>()

    /**
     * Hermes only accepts `setBreakpointByUrl` with an exact `url`. A `urlRegex` breakpoint is turned
     * into one for the first loaded script it matches; null when none matches.
     */
    private fun withExactUrl(message: JsonObject): JsonObject? {
        val params = message["params"] as? JsonObject ?: return message
        params["url"].str()?.let { url ->
            // Debuggers may send the URL percent-decoded (`src/app` for `src%2Fapp`); Hermes matches
            // exactly, so use the URL the app reported.
            if (url in scriptUrls) return message
            val decoded = decode(url)
            val reported = scriptUrls.firstOrNull { decode(it) == decoded } ?: return message
            return JsonObject(message + ("params" to JsonObject(params + ("url" to JsonPrimitive(reported)))))
        }
        val pattern = params["urlRegex"].str() ?: return message
        val regex = runCatching { Regex(pattern) }.getOrNull() ?: return null
        val url = scriptUrls.firstOrNull { regex.containsMatchIn(it) } ?: return null
        val newParams = JsonObject(params - "urlRegex" + ("url" to JsonPrimitive(url)))
        return JsonObject(message + ("params" to newParams))
    }

    private val scriptUrlsById = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Hermes leaves `url` empty in `Debugger.paused` call frames; debuggers use it to find the
     * script's source map, so it is filled in from the scripts the app reported.
     */
    private fun withCallFrameUrls(message: JsonObject): JsonObject {
        val params = message["params"] as? JsonObject ?: return message
        val frames = params["callFrames"] as? kotlinx.serialization.json.JsonArray ?: return message
        val fixed = frames.map { element ->
            val frame = element as? JsonObject ?: return@map element
            if (!frame["url"].str().isNullOrEmpty()) return@map frame
            val scriptId = (frame["location"] as? JsonObject)?.get("scriptId").str() ?: return@map frame
            val url = scriptUrlsById[scriptId] ?: return@map frame
            JsonObject(frame + ("url" to JsonPrimitive(url)))
        }
        return JsonObject(message + ("params" to JsonObject(params + ("callFrames" to kotlinx.serialization.json.JsonArray(fixed)))))
    }

    /**
     * For exception pauses Hermes sends `data` as `{"description": "Error: ..."}`: neither the
     * RemoteObject debuggers expect nor an `objectId` to inspect it with. WebStorm fails on the
     * missing `type`, and on an object without an id, and drops the connection; so the exception is
     * passed on as its message text.
     */
    private fun withExceptionValue(message: JsonObject): JsonObject {
        val params = message["params"] as? JsonObject ?: return message
        val data = params["data"] as? JsonObject ?: return message
        if (data["type"] != null && (data["type"].str() != "object" || data["objectId"] != null)) return message
        val description = data["description"].str() ?: data["value"].str() ?: "Exception"
        val value = buildJsonObject {
            put("type", "string")
            put("value", description)
            put("description", description)
        }
        return JsonObject(message + ("params" to JsonObject(params + ("data" to value))))
    }

    private fun decode(url: String): String =
        runCatching { java.net.URLDecoder.decode(url.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(url)

    /**
     * React Native asks Metro for source maps with `sourcePaths=url-server` (sources such as
     * `/[metro-project]/src/App.tsx`, meant for React Native DevTools). IDE debuggers need file
     * paths to map breakpoints, so they are given `sourcePaths=absolute` maps instead.
     */
    private fun withAbsoluteSourcePaths(message: JsonObject): JsonObject {
        val params = message["params"] as? JsonObject ?: return message
        val mapUrl = params["sourceMapURL"].str() ?: return message
        if ("sourcePaths=url-server" !in mapUrl) return message
        val newParams = JsonObject(params + ("sourceMapURL" to JsonPrimitive(mapUrl.replace("sourcePaths=url-server", "sourcePaths=absolute"))))
        return JsonObject(message + ("params" to newParams))
    }

    private fun fromUpstream(text: String) {
        // Cheap check before parsing: only responses carry an "id".
        val message = runCatching { CdpClient.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val id = message["id"]?.jsonPrimitive?.content?.toIntOrNull()
        if (id != null) {
            val target = pending.remove(id) ?: return
            if (target.method?.startsWith("Debugger.setBreakpoint") == true) {
                recentCommands += "  -> ${(message["result"] ?: message["error"]).toString().take(300)}"
            }
            target.connection.send(JsonObject(message + ("id" to JsonPrimitive(target.originalId))).toString())
        } else if (message["method"] != null) {
            var outgoing = text
            if (message["method"].str() == "Debugger.paused") {
                pausedEvents.incrementAndGet()
                val withUrls = withExceptionValue(withCallFrameUrls(message))
                val frame = ((withUrls["params"] as? JsonObject)?.get("callFrames") as? kotlinx.serialization.json.JsonArray)?.firstOrNull() as? JsonObject
                recentCommands += "  paused at ${frame?.get("location")} url=${frame?.get("url").str()?.take(60)} fn=${frame?.get("functionName").str()} reason=${(message["params"] as? JsonObject)?.get("reason").str()}"
                outgoing = withUrls.toString()
            }
            if (message["method"].str() == "Debugger.scriptParsed") {
                val params = message["params"] as? JsonObject
                val url = params?.get("url").str()
                if (url != null && url.isNotEmpty() && scriptUrls.size < 2000) scriptUrls += url
                val scriptId = params?.get("scriptId").str()
                if (scriptId != null && url != null && scriptUrlsById.size < 5000) scriptUrlsById[scriptId] = url
                url?.takeIf { it.startsWith("http") && ".bundle" in it }
                    ?.let { if (knownBundles.size < 50) knownBundles += it }
                if (url != null && "/src/" in url) recentCommands += "  scriptParsed ${scriptId} ${url.take(70)} map=${params?.get("sourceMapURL").str()?.take(50)}"
                outgoing = withAbsoluteSourcePaths(message).toString()
            }
            frontends.forEach { it.send(outgoing) }
        }
    }

    val frontendCount: Int get() = frontends.size

    override fun close() {
        upstream.rawListener = null
        server.close()
    }

    companion object {
        const val PAGE_ID = "dockside-app"
    }
}
