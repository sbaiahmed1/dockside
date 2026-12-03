package dev.dockside.mcp

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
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
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import javax.imageio.ImageIO

/**
 * The MCP endpoint, without the HTTP: what a JSON-RPC request is answered with. MCP's "Streamable
 * HTTP" transport, answering each request with plain JSON (no event stream, no sessions): enough for
 * `@dockside/mcp`, and for any MCP client given the address and key.
 */
class McpEndpoint(
    private val token: String,
    private val version: String,
    private val tools: () -> List<DocksideTool>,
    private val projects: () -> List<Project>,
) {
    class Reply(val status: Int, val body: String?)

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
            }
            "ping" -> JsonObject(emptyMap())
            "tools/list" -> buildJsonObject {
                putJsonArray("tools") {
                    for (t in tools()) addJsonObject {
                        put("name", t.name)
                        put("description", t.description)
                        put("inputSchema", t.inputSchema())
                    }
                }
            }
            "tools/call" -> call(params, headers("X-Dockside-Project"))
            else -> return Reply(200, error(id, -32601, "Unknown method $name."))
        }
        return Reply(200, buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString())
    }

    private fun call(params: JsonObject, projectPath: String?): JsonObject {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull ?: return failure("No tool named.")
        val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val project = when (val chosen = chooseProject(projectPath)) {
            is Chosen.One -> chosen.project
            is Chosen.None -> return failure(chosen.why)
        }
        val tool = tools().firstOrNull { it.name == name } ?: return failure("Unknown tool $name.")
        return try {
            val output = runBlocking {
                tool.params.filter { it.required && (arguments[it.name] == null || arguments[it.name] is JsonNull) }
                    .takeIf { it.isNotEmpty() }?.let { missing -> throw ToolError("Missing argument ${missing.joinToString { it.name }}.") }
                tool.run(project, ToolArgs(arguments, tool.params))
            }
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
            thisLogger().info("Dockside tool $name failed", e)
            failure("$name failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private sealed interface Chosen {
        class One(val project: Project) : Chosen
        class None(val why: String) : Chosen
    }

    /** The project asked for (by its folder, or a folder inside it), or the only one open. */
    private fun chooseProject(path: String?): Chosen {
        val open = projects().filter { !it.isDisposed && it.basePath != null }
        if (open.isEmpty()) return Chosen.None("No project is open in the IDE.")
        if (!path.isNullOrBlank()) {
            val asked = File(path).absoluteFile.normalize()
            open.filter { asked.startsWith(File(it.basePath!!).absoluteFile.normalize()) }
                .maxByOrNull { it.basePath!!.length }?.let { return Chosen.One(it) }
        }
        open.singleOrNull()?.let { return Chosen.One(it) }
        return Chosen.None("Several projects are open (${open.joinToString { it.basePath!! }}): set DOCKSIDE_PROJECT to the one to use.")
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
class McpHttp(endpoint: McpEndpoint, port: Int) {
    private val server: HttpServer = runCatching { HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 16) }
        .getOrElse { HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16) }
    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "Dockside MCP").apply { isDaemon = true } }

    val port: Int get() = server.address.port

    init {
        server.createContext("/mcp") { exchange -> serve(exchange, endpoint) }
        server.executor = executor
        server.start()
    }

    private fun serve(exchange: HttpExchange, endpoint: McpEndpoint) {
        exchange.use {
            val body = if (exchange.requestMethod == "POST") exchange.requestBody.readNBytes(MAX_REQUEST).toString(Charsets.UTF_8) else ""
            val reply = endpoint.handle(exchange.requestMethod, { exchange.requestHeaders.getFirst(it) }, body)
            if (reply.status == 405) exchange.responseHeaders.add("Allow", "POST")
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

/**
 * Dockside's own MCP server, for agents outside the IDE (Claude Code, Claude Desktop): the same
 * tools as in the IDE's MCP server, without needing it. It listens on the loopback interface with a
 * key, and says where in `~/.dockside/instances/<pid>.json` (only the user can read it), with the
 * open projects; `@dockside/mcp` reads that file, so its setup never names a port or key. The file
 * goes when the IDE closes.
 */
@Service(Service.Level.APP)
class DocksideMcpServer : Disposable {
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val version = PluginManagerCore.getPlugin(PluginId.getId("dev.dockside.reactnative"))?.version ?: "dev"
    private val http = McpHttp(McpEndpoint(token, version, { DocksideTools.all }, { ProjectManager.getInstance().openProjects.toList() }), PREFERRED_PORT)
    private val file = File(instancesDir(), "${ProcessHandle.current().pid()}.json")
    private val shutdownHook = Thread { file.delete() }

    val port: Int get() = http.port

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
            override fun projectClosed(project: Project) = update()
        })
        runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }
        update()
    }

    /** Writes the instance file again, with the projects open now. */
    fun update() {
        val projects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed && it.basePath != null }
        val json = buildJsonObject {
            put("pid", ProcessHandle.current().pid())
            put("port", http.port)
            put("token", token)
            put("protocol", DocksideTools.PROTOCOL)
            put("version", version)
            put("ide", ApplicationInfo.getInstance().fullApplicationName)
            putJsonArray("projects") {
                for (p in projects) addJsonObject { put("name", p.name); put("path", p.basePath!!) }
            }
        }
        runCatching { writePrivately(file, json.toString()) }.onFailure { thisLogger().warn("Could not write ${file.path}", it) }
    }

    override fun dispose() {
        http.stop()
        file.delete()
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
    }

    /** Starts the server, and lists the project, when a project opens. */
    class Startup : ProjectActivity {
        override suspend fun execute(project: Project) {
            getInstance().update()
        }
    }

    companion object {
        const val PREFERRED_PORT = 47822

        fun getInstance(): DocksideMcpServer = service()

        fun instancesDir(): File = File(System.getProperty("user.home"), ".dockside/instances")

        /** Written whole (a reader never sees half a file) and readable by the user only: it holds the key. */
        internal fun writePrivately(file: File, text: String) {
            val dir = file.parentFile
            dir.mkdirs()
            runCatching { Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------")) }
            val temp = File(dir, ".${file.name}.tmp")
            temp.delete()
            runCatching { Files.createFile(temp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) }
                .onFailure { temp.createNewFile() }
            temp.writeText(text)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}
