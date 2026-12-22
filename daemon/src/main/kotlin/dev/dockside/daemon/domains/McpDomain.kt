package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.mcp.McpHost
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.McpAgent
import dev.dockside.daemon.protocol.McpAgents
import dev.dockside.daemon.protocol.McpInfo
import dev.dockside.daemon.protocol.McpLaunch
import dev.dockside.daemon.protocol.McpProtocol
import dev.dockside.daemon.protocol.McpSetupResult
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.mcp.AgentSetup
import dev.dockside.mcp.ClaudeSetup
import dev.dockside.mcp.DocksideTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Agents (docs/vscode/agents/mcp.md): the endpoint the daemon hosts, and the setup of Claude and other agents (core [ClaudeSetup], [AgentSetup]). */
class McpDomain(private val context: () -> DocksideContext, private val host: () -> McpHost?) : Domain {
    private fun launch() = ClaudeSetup.launch(ClaudeSetup.node(context()))

    private fun result(r: Result<String>) = McpSetupResult(r.isSuccess, r.getOrElse { it.message ?: "It did not work." })

    override fun register(connection: RpcConnection) {
        connection.handle(McpProtocol.info) {
            context()
            val h = host() ?: throw RpcException(RpcErrors.NOT_AVAILABLE, "Dockside's MCP server could not start: see the daemon log.")
            McpInfo(h.url, h.token, DocksideTools.PROTOCOL, h.version, h.instanceFile.path)
        }
        connection.handle(McpProtocol.launch) {
            val l = withContext(Dispatchers.IO) { launch() }
            McpLaunch(l.command, l.args, l.path, l.display(), ClaudeSetup.Launch("claude", ClaudeSetup.claudeCodeCommand(l).drop(1), "").display())
        }
        connection.handle(McpProtocol.addToClaudeCode) {
            withContext(Dispatchers.IO) { result(ClaudeSetup.addToClaudeCode(launch())) }
        }
        connection.handle(McpProtocol.addToClaudeDesktop) {
            withContext(Dispatchers.IO) { result(ClaudeSetup.addToClaudeDesktop(launch())) }
        }
        connection.handle(McpProtocol.agents) {
            withContext(Dispatchers.IO) { McpAgents(AgentSetup.found().map { McpAgent(it.id, it.label, it.config().path) }) }
        }
        connection.handle(McpProtocol.addToAgent) { p ->
            val agent = AgentSetup.find(p.id) ?: throw RpcException(RpcErrors.INVALID_PARAMS, "Unknown agent ${p.id}.")
            withContext(Dispatchers.IO) { result(agent.add(launch())) }
        }
    }

    override fun start(ctx: DocksideContext, events: EventHub) = Unit
}
