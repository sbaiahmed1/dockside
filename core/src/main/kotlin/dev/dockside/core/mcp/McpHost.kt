package dev.dockside.core.mcp

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.docksideLog
import dev.dockside.mcp.DocksideTools
import java.security.SecureRandom

/**
 * Dockside's own MCP server for one host (an IDE, or the VS Code daemon): a key, the loopback endpoint
 * serving [DocksideTools], and the [McpInstanceFile] that tells `dockside-mcp` where it listens and which
 * projects it has. [ide] names the host in that file; [projects] is read at each call and each [update].
 */
class McpHost(
    private val ide: String,
    val version: String,
    private val projects: () -> List<McpProject<DocksideContext>>,
    port: Int = PREFERRED_PORT,
    private val instance: McpInstanceFile = McpInstanceFile(),
) {
    private val log = docksideLog()
    val token: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val http = McpHttp(McpEndpoint(token, version, { DocksideTools.all }, projects, DocksideTools.INSTRUCTIONS), port)
    private val shutdownHook = Thread { instance.delete() }

    val port: Int get() = http.port
    val url: String get() = "http://127.0.0.1:$port/mcp"
    val instanceFile get() = instance.file

    init {
        runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }
    }

    /** Writes the instance file again, with the projects there are now. */
    fun update() {
        runCatching { instance.write(port, token, DocksideTools.PROTOCOL, version, ide, projects()) }
            .onFailure { log.warn("Could not write ${instance.file.path}", it) }
    }

    /** Stops the endpoint and deletes the instance file. */
    fun stop() {
        http.stop()
        instance.delete()
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
    }

    companion object {
        const val PREFERRED_PORT = 47822
    }
}
