package dev.dockside.core.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.dockside.core.host.docksideLog
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.Executors
import javax.imageio.ImageIO

/** An open project, as an MCP call can ask for it by folder: [handle] is what the tools run in. */
class McpProject<P>(val name: String, val path: String, val handle: P)

/**
 * The MCP endpoint, without the HTTP: what a JSON-RPC request is answered with. MCP's "Streamable
 * HTTP" transport, answering each request with plain JSON (no event stream): enough for `dockside-mcp`,
 * and for any MCP client given the address and key. A session is only a name for the client, given by
 * `initialize` or by the client itself, so that a tool can tell agents apart; none is needed.
 */
class McpEndpoint<P>(
    private val token: String,
    private val version: String,
    private val tools: () -> List<McpTool<P>>,
    private val projects: () -> List<McpProject<P>>,
    /** What `initialize` tells the agent about the tools as a whole (VS Code chat reads it here). */
    private val instructions: String? = null,
) {
    private val log = docksideLog()

    class Reply(val status: Int, val body: String?, val headers: Map<String, String> = emptyMap())

    fun handle(method: String, headers: (String) -> String?, body: String): Reply {
        if (method != "POST") return Reply(405, null)
        // A page in a browser could reach a loopback address; only local programs, which send no Origin, may.
        headers("Origin")?.let { origin -> if (!isLocal(origin)) return Reply(403, null) }
        if (headers("Authorization") != "Bearer $token") return Reply(401, null)
        val request = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return Reply(400, error(JsonNull, -32700, "Not a JSON-RPC request."))
        val id = request["id"]
        val name = (request["method"] as? JsonPrimitive)?.contentOrNull
            ?: return Reply(400, error(id ?: JsonNull, -32600, "No method."))
        // A notification (no id) is acknowledged without an answer.
        if (id == null) return Reply(202, null)
        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        val result: JsonElement = when (name) {
            "initialize" -> buildJsonObject {
                val asked = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
                put("protocolVersion", if (asked in MCP_VERSIONS) asked else MCP_VERSIONS.last())
                putJsonObject("capabilities") { putJsonObject("tools") {} }
                putJsonObject("serverInfo") {
                    put("name", "dockside")
                    put("version", version)
                }
                instructions?.let { put("instructions", it) }
            }
            "ping" -> JsonObject(emptyMap())
            "tools/list" -> buildJsonObject {
                // `all` is Dockside's own: `dockside-mcp tools`, for scripts, shows the unlisted ones too.
                val all = (params["all"] as? JsonPrimitive)?.booleanOrNull == true
                putJsonArray("tools") {
                    for (t in tools()) if (all || !t.hints.unlisted) add(t.listing())
                }
            }
            "tools/call" -> call(params, headers("X-Dockside-Project"), session(headers))
            else -> return Reply(200, error(id, -32601, "Unknown method $name."))
        }
        return Reply(200, buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString(), if (name == "initialize") mapOf(SESSION to newSession(params)) else emptyMap())
    }

    /** The names of the programs that connected, by the session given to them; the ones not heard of for longest go first. */
    private val clients = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_CLIENTS
    }

    private fun session(headers: (String) -> String?): McpSession? {
        val id = headers(SESSION)?.takeIf { it.isNotBlank() && it.length <= MAX_SESSION } ?: return null
        return McpSession(id, headers(CLIENT) ?: synchronized(clients) { clients[id] })
    }

    /** A new session for a client that says who it is in [params]. */
    private fun newSession(params: JsonObject): String {
        val id = java.util.UUID.randomUUID().toString()
        val name = ((params["clientInfo"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
        if (name != null) synchronized(clients) { clients[id] = name.take(MAX_SESSION) }
        return id
    }

    private fun call(params: JsonObject, projectPath: String?, session: McpSession?): JsonObject {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull ?: return failure("No tool named.")
        val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val project = when (val chosen = chooseProject(projectPath)) {
            is Chosen.One<P> -> chosen.project.handle
            is Chosen.None<P> -> return failure(chosen.why)
        }
        val tool = tools().firstOrNull { it.name == name } ?: return failure("Unknown tool $name.")
        return try {
            val output = runBlocking(session ?: EmptyCoroutineContext) { tool.call(project, arguments) }
            buildJsonObject {
                putJsonArray("content") {
                    output.image?.let { file -> image(file)?.let { data -> addJsonObject { put("type", "image"); put("data", data); put("mimeType", "image/jpeg") } } }
                    addJsonObject { put("type", "text"); put("text", output.text) }
                }
                put("isError", false)
            }
        } catch (e: ToolError) {
            failure(e.message ?: "$name failed.")
        } catch (e: Exception) {
            log.info("Dockside tool $name failed", e)
            failure("$name failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private sealed interface Chosen<P> {
        class One<P>(val project: McpProject<P>) : Chosen<P>
        class None<P>(val why: String) : Chosen<P>
    }

    /** The project asked for (by its folder, or a folder inside it), or the only one open. */
    private fun chooseProject(path: String?): Chosen<P> {
        val open = projects()
        if (open.isEmpty()) return Chosen.None("No project is open in the IDE.")
        if (!path.isNullOrBlank()) {
            val asked = File(path).absoluteFile.normalize()
            open.filter { asked.startsWith(File(it.path).absoluteFile.normalize()) }
                .maxByOrNull { it.path.length }?.let { return Chosen.One(it) }
        }
        open.singleOrNull()?.let { return Chosen.One(it) }
        return Chosen.None("Several projects are open (${open.joinToString { it.path }}): set DOCKSIDE_PROJECT to the one to use.")
    }

    private fun failure(message: String) = buildJsonObject {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", message) } }
        put("isError", true)
    }

    private fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }.toString()

    companion object {
        /** MCP versions answered in; the newest is offered to a client asking for another. */
        val MCP_VERSIONS = listOf("2024-11-05", "2025-03-26", "2025-06-18")

        /** MCP's own header for the session: `initialize` answers with one, and clients send it back. */
        const val SESSION = "Mcp-Session-Id"
        /** The program that a client passes calls on for (`dockside-mcp`), as it named itself. */
        const val CLIENT = "X-Dockside-Client"
        private const val MAX_CLIENTS = 256
        /** A longer name is no name: cut, two clients could share one. */
        private const val MAX_SESSION = 256

        private fun isLocal(origin: String): Boolean {
            val host = runCatching { URI(origin).host }.getOrNull() ?: return false
            return host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1"
        }

        /** A screenshot as JPEG, at most 1280 pixels on its long side (what models read well, and small). */
        internal fun image(file: File): String? = runCatching {
            val source = ImageIO.read(file) ?: return null
            val scale = minOf(1.0, 1280.0 / maxOf(source.width, source.height))
            val w = maxOf(1, (source.width * scale).toInt())
            val h = maxOf(1, (source.height * scale).toInt())
            val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            image.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                drawImage(source, 0, 0, w, h, null)
                dispose()
            }
            val out = ByteArrayOutputStream()
            ImageIO.write(image, "jpg", out)
            Base64.getEncoder().encodeToString(out.toByteArray())
        }.getOrNull()
    }
}

/** Serves an [McpEndpoint] over HTTP on the loopback interface, at `/mcp`. */
class McpHttp(endpoint: McpEndpoint<*>, port: Int) {
    private val server: HttpServer = runCatching { HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 16) }
        .getOrElse { HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16) }
    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "Dockside MCP").apply { isDaemon = true } }

    val port: Int get() = server.address.port

    init {
        server.createContext("/mcp") { exchange -> serve(exchange, endpoint) }
        server.executor = executor
        server.start()
    }

    private fun serve(exchange: HttpExchange, endpoint: McpEndpoint<*>) {
        exchange.use {
            val body = if (exchange.requestMethod == "POST") exchange.requestBody.readNBytes(MAX_REQUEST).toString(Charsets.UTF_8) else ""
            val reply = endpoint.handle(exchange.requestMethod, { exchange.requestHeaders.getFirst(it) }, body)
            if (reply.status == 405) exchange.responseHeaders.add("Allow", "POST")
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = reply.body?.toByteArray(Charsets.UTF_8)
            if (bytes == null) {
                exchange.sendResponseHeaders(reply.status, -1)
            } else {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
    }

    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }

    private companion object {
        const val MAX_REQUEST = 4 * 1024 * 1024
    }
}
