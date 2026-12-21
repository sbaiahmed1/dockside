package dev.dockside.ide

import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.docksideLog
import dev.dockside.core.mcp.McpEndpoint
import dev.dockside.core.mcp.McpHttp
import dev.dockside.core.mcp.McpInstanceFile
import dev.dockside.core.mcp.McpProject
import dev.dockside.host.dockside
import dev.dockside.mcp.DocksideTools
import java.security.SecureRandom

/**
 * Dockside's own MCP server, for agents outside the IDE (Claude Code, Claude Desktop): the same
 * tools as in the IDE's MCP server, without needing it. It listens on the loopback interface with a
 * key, and says where in an [McpInstanceFile], with the open projects. The endpoint, its HTTP server
 * and the file are the core's; this is the IDE's part: its name, the plugin's version and its projects.
 */
@Service(Service.Level.APP)
class DocksideMcpServer : Disposable {
    private val log = docksideLog()
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val version = (DocksideMcpServer::class.java.classLoader as? PluginAwareClassLoader)?.pluginDescriptor?.version ?: "dev"
    private val http = McpHttp(McpEndpoint(token, version, { DocksideTools.all }, ::projects, DocksideTools.INSTRUCTIONS), PREFERRED_PORT)
    private val instance = McpInstanceFile()
    private val shutdownHook = Thread { instance.delete() }

    val port: Int get() = http.port

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
            override fun projectClosed(project: Project) = update()
        })
        runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }
        update()
    }

    private fun projects(): List<McpProject<DocksideContext>> = ProjectManager.getInstance().openProjects
        .filter { !it.isDisposed && it.basePath != null }
        .map { McpProject(it.name, it.basePath!!, it.dockside) }

    /** Writes the instance file again, with the projects open now. */
    fun update() {
        runCatching { instance.write(http.port, token, DocksideTools.PROTOCOL, version, ApplicationInfo.getInstance().fullApplicationName, projects()) }
            .onFailure { log.warn("Could not write ${instance.file.path}", it) }
    }

    override fun dispose() {
        http.stop()
        instance.delete()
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
    }
}
