package dev.dockside.mcp

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import dev.dockside.util.Cli
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.Dockside
import dev.dockside.project.NodeCommands
import dev.dockside.project.RnProjectDetector
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * Connects Claude to Dockside: adds `dockside-mcp` to Claude Code (with its `claude mcp add`) and
 * to Claude Desktop (in its configuration file), started with this machine's Node.
 */
object ClaudeSetup {
    const val SERVER_NAME = "dockside"
    const val PACKAGE = "dockside-mcp"

    /** How Claude starts `dockside-mcp`; [path] is what it needs on PATH (Claude Desktop starts with almost none). */
    data class Launch(val command: String, val args: List<String>, val path: String) {
        /** The command line, quoted for a shell where needed. */
        fun display(): String = (listOf(command) + args).joinToString(" ") { if (it.any { c -> c.isWhitespace() || c in "'\"$&;|<>()" }) "'$it'" else it }
    }

    private fun shellPath(): String = Dockside.host.shellEnv("PATH") ?: System.getenv("PATH").orEmpty()

    private fun onPath(name: String, path: String = shellPath()): File? =
        path.split(File.pathSeparatorChar).filter { it.isNotBlank() }.map { File(it, name) }.firstOrNull { it.canExecute() }

    fun node(ctx: DocksideContext?): String =
        ctx?.let { c -> RnProjectDetector.detect(c)?.let { NodeCommands(c, it).node } }?.takeIf { File(it).isAbsolute }
            ?: onPath("node")?.path
            ?: "node"

    /**
     * A copy installed with `npm install -g` (for example from a `.tgz` before it is on npm) is
     * started directly; otherwise npx fetches the published package.
     */
    fun launch(node: String, path: String = shellPath()): Launch {
        val nodeDir = File(node).parentFile?.path
        val launchPath = listOfNotNull(nodeDir, "/usr/local/bin", "/opt/homebrew/bin", "/usr/bin", "/bin").distinct().joinToString(File.pathSeparator)
        val installed = onPath("dockside-mcp", listOfNotNull(nodeDir, path).joinToString(File.pathSeparator))
            ?.let { runCatching { it.canonicalFile }.getOrNull() }
            ?.takeIf { it.isFile }
        if (installed != null) return Launch(node, listOf(installed.path), launchPath)
        val npx = nodeDir?.let { File(it, "npx") }?.takeIf { it.canExecute() }?.path ?: "npx"
        return Launch(npx, listOf("-y", PACKAGE), launchPath)
    }

    /** The `claude mcp add` command line, for every project of this user. */
    fun claudeCodeCommand(launch: Launch): List<String> =
        listOf("claude", "mcp", "add", "--scope", "user", SERVER_NAME, "--", launch.command) + launch.args

    /** Claude Code's command-line tool, where its installers put it. */
    fun claudeCli(path: String = shellPath()): File? {
        val home = System.getProperty("user.home")
        return onPath("claude", path)
            ?: listOf("$home/.claude/local/claude", "$home/.local/bin/claude", "/opt/homebrew/bin/claude", "/usr/local/bin/claude")
                .map(::File).firstOrNull { it.canExecute() }
    }

    /** Adds Dockside to Claude Code, replacing an earlier entry. Returns what to tell the user. */
    fun addToClaudeCode(launch: Launch, cli: File? = claudeCli()): Result<String> = runCatching {
        val claude = cli ?: error("Claude Code isn't installed (no claude command found). Run this in a terminal once it is:\n${claudeCodeCommand(launch).joinToString(" ")}")
        fun run(args: List<String>) = runBlocking {
            Cli.run(listOf(claude.path) + args, 60.seconds, env = Dockside.host.shellEnvironment() + ("PATH" to launch.path + File.pathSeparator + shellPath()))
        }
        run(listOf("mcp", "remove", "--scope", "user", SERVER_NAME))
        val added = run(claudeCodeCommand(launch).drop(1))
        if (added.exitCode != 0) error((added.stderr.ifBlank { added.stdout }).trim().ifEmpty { "claude mcp add failed (exit ${added.exitCode})." })
        "Added to Claude Code for all your projects. Start a new Claude Code session to use it."
    }

    /** Claude Desktop's configuration file: in Application Support on macOS, `%APPDATA%\Claude` on Windows, `~/.config/Claude` elsewhere. */
    fun claudeDesktopConfig(
        os: String = System.getProperty("os.name"),
        home: String = System.getProperty("user.home"),
        appData: String? = System.getenv("APPDATA"),
    ): File = when {
        os.startsWith("Mac") -> File(home, "Library/Application Support/Claude/claude_desktop_config.json")
        os.startsWith("Windows") -> File(appData ?: "$home/AppData/Roaming", "Claude/claude_desktop_config.json")
        else -> File(home, ".config/Claude/claude_desktop_config.json")
    }

    /** [config] (Claude Desktop's configuration, or null when there is none) with Dockside added; the rest is kept. */
    fun withDockside(config: String?, launch: Launch): String {
        val root = config?.takeIf { it.isNotBlank() }?.let {
            runCatching { Json.parseToJsonElement(it).jsonObject }.getOrElse { throw IllegalStateException("Claude Desktop's configuration isn't valid JSON; fix it first.") }
        } ?: JsonObject(emptyMap())
        val servers = (root["mcpServers"] as? JsonObject) ?: JsonObject(emptyMap())
        val entry = buildJsonObject {
            put("command", launch.command)
            putJsonArray("args") { launch.args.forEach { add(JsonPrimitive(it)) } }
            putJsonObject("env") { put("PATH", launch.path) }
        }
        val updated = JsonObject(root + ("mcpServers" to JsonObject(servers + (SERVER_NAME to entry))))
        return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), updated) + "\n"
    }

    /** Adds Dockside to Claude Desktop's configuration (keeping a copy of the previous one). */
    fun addToClaudeDesktop(launch: Launch, file: File = claudeDesktopConfig()): Result<String> = runCatching {
        val old = file.takeIf { it.isFile }?.readText()
        val text = withDockside(old, launch)
        file.parentFile.mkdirs()
        if (old != null) File(file.path + ".bak").writeText(old)
        file.writeText(text)
        "Added to Claude Desktop. Quit and reopen Claude Desktop to use it."
    }
}
