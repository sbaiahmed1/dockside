package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** Where the daemon's MCP endpoint listens and its key; [instanceFile] is what `dockside-mcp` reads. */
@Serializable
data class McpInfo(val url: String, val token: String, val protocol: Int, val version: String, val instanceFile: String)

/** How Claude starts `dockside-mcp`: [display] is the line quoted for a shell, [claudeCode] the whole `claude mcp add` command. */
@Serializable
data class McpLaunch(val command: String, val args: List<String>, val path: String, val display: String, val claudeCode: String)

@Serializable
data class McpSetupResult(val ok: Boolean, val message: String)

/** An agent on this Mac, other than Claude, that Dockside can be added to; [config] is the file that changes. */
@Serializable
data class McpAgent(val id: String, val label: String, val config: String)

@Serializable
data class McpAgents(val agents: List<McpAgent>)

@Serializable
data class McpAddToAgentParams(val id: String)

/** Agents (docs/vscode/agents/mcp.md): the daemon's MCP endpoint, and connecting Claude to it through dockside-mcp. */
object McpProtocol {
    val info = Method("mcp.info", EMPTY, McpInfo.serializer())
    val launch = Method("mcp.launch", EMPTY, McpLaunch.serializer())
    val addToClaudeCode = Method("mcp.addToClaudeCode", EMPTY, McpSetupResult.serializer())
    val addToClaudeDesktop = Method("mcp.addToClaudeDesktop", EMPTY, McpSetupResult.serializer())

    val agents = Method("mcp.agents", EMPTY, McpAgents.serializer())
    val addToAgent = Method("mcp.addToAgent", McpAddToAgentParams.serializer(), McpSetupResult.serializer())

    val all = listOf(info, launch, addToClaudeCode, addToClaudeDesktop, agents, addToAgent)
    val events = emptyList<dev.dockside.daemon.rpc.Event<*>>()
}
