package dev.dockside.mcp

import dev.dockside.core.host.Dockside
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Connects the agents other than Claude ([ClaudeSetup]) that this Mac has: adds `dockside-mcp` to the
 * configuration each reads for every project, and leaves the rest of the file as it is.
 */
object AgentSetup {
    /** [home] and [env] are given by tests; [found] tells whether the agent is on this Mac. */
    class Places(val home: File = File(System.getProperty("user.home")), val env: (String) -> String? = { Dockside.host.shellEnv(it) }, val applications: File = File("/Applications")) {
        internal fun folder(variable: String, name: String) = env(variable)?.takeIf { it.isNotBlank() }?.let(::File) ?: File(home, name)
    }

    enum class Agent(val id: String, val label: String, private val after: String) {
        CURSOR("cursor", "Cursor", "Turn it on in Cursor's settings if it asks.") {
            override fun config(places: Places) = File(places.home, ".cursor/mcp.json")
            override fun found(places: Places) = config(places).parentFile.isDirectory || File(places.applications, "Cursor.app").isDirectory
            override fun with(config: String?, launch: ClaudeSetup.Launch) = withServer(config, "mcpServers", entry(launch, "stdio"), label)
        },
        CODEX("codex", "Codex", "Start a new Codex session to use it. The Codex command, its editor extension and the ChatGPT app share this file.") {
            override fun config(places: Places) = File(places.folder("CODEX_HOME", ".codex"), "config.toml")
            override fun with(config: String?, launch: ClaudeSetup.Launch) = CodexConfig.withDockside(config.orEmpty(), launch)
        },
        COPILOT_CLI("copilot-cli", "GitHub Copilot CLI", "Start a new Copilot session to use it.") {
            override fun config(places: Places) = File(places.folder("COPILOT_HOME", ".copilot"), "mcp-config.json")
            override fun with(config: String?, launch: ClaudeSetup.Launch) =
                withServer(config, "mcpServers", JsonObject(entry(launch, "local") + ("tools" to Json.parseToJsonElement("""["*"]"""))), label)
        },
        COPILOT_JETBRAINS("copilot-jetbrains", "GitHub Copilot in JetBrains IDEs", "Open Copilot Chat in agent mode to use it.") {
            override fun config(places: Places) = File(places.home, ".config/github-copilot/intellij/mcp.json")
            override fun with(config: String?, launch: ClaudeSetup.Launch) = withServer(config, "servers", entry(launch, "stdio"), label)
        };

        /** The file it reads for every project. */
        abstract fun config(places: Places = Places()): File

        /** [config] (null when there is none yet) with Dockside added, or its entry replaced. */
        abstract fun with(config: String?, launch: ClaudeSetup.Launch): String

        /** Whether this Mac has it: its folder is there. */
        open fun found(places: Places = Places()): Boolean = config(places).parentFile.isDirectory

        /** Adds Dockside for all projects, keeping a copy of the previous file. Returns what to tell the user. */
        fun add(launch: ClaudeSetup.Launch, places: Places = Places()): Result<String> = runCatching {
            write(config(places)) { with(it, launch) }
            "Added to $label for all your projects. $after"
        }
    }

    fun found(places: Places = Places()): List<Agent> = Agent.entries.filter { it.found(places) }

    fun find(id: String): Agent? = Agent.entries.firstOrNull { it.id == id }

    /** Changes [file], keeping the old one as `.bak` with the same permissions: such files can hold keys. */
    internal fun write(file: File, change: (String?) -> String) {
        val old = file.takeIf { it.isFile }?.readText()
        val text = change(old)
        file.parentFile.mkdirs()
        if (old != null) Files.copy(file.toPath(), File(file.path + ".bak").toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        file.writeText(text)
    }

    /** How a JSON configuration says to start `dockside-mcp`; [type] is left out where the client knows only one. */
    internal fun entry(launch: ClaudeSetup.Launch, type: String? = null): JsonObject = buildJsonObject {
        type?.let { put("type", it) }
        put("command", launch.command)
        putJsonArray("args") { launch.args.forEach { add(JsonPrimitive(it)) } }
        // An app opened from the Dock starts it with almost nothing on PATH.
        putJsonObject("env") { put("PATH", launch.path) }
    }

    /** [config] with Dockside's [entry] among the servers under [key]; the rest is kept. [owner] is named when it cannot be read. */
    internal fun withServer(config: String?, key: String, entry: JsonObject, owner: String): String {
        val root = config?.takeIf { it.isNotBlank() }?.let {
            runCatching { Json.parseToJsonElement(it).jsonObject }.getOrElse { throw IllegalStateException("$owner's configuration isn't valid JSON; fix it first.") }
        } ?: JsonObject(emptyMap())
        val servers = root[key]?.let { it as? JsonObject ?: throw IllegalStateException("$owner's configuration has a \"$key\" that isn't an object; fix it first.") } ?: JsonObject(emptyMap())
        val updated = JsonObject(root + (key to JsonObject(servers + (ClaudeSetup.SERVER_NAME to entry))))
        return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), updated) + "\n"
    }
}

/** Codex's `config.toml`, changed as text so that comments and layout stay. */
internal object CodexConfig {
    private const val NAME = ClaudeSetup.SERVER_NAME
    private fun key(name: String) = """\s*(?:$name|"$name"|'$name')\s*"""
    private val HEADER = Regex("""^\s*\[.*""")
    /** `[mcp_servers.dockside]` and its `env`, which are written again; approvals under `tools` stay. */
    private val OURS = Regex("""^\s*\[${key("mcp_servers")}\.${key(NAME)}(?:\.${key("env")})?\]\s*(?:#.*)?$""")
    private val SERVERS = Regex("""^\s*\[${key("mcp_servers")}\]\s*(?:#.*)?$""")
    /** Dockside, or all servers, written without a table of their own: a table added beside them would make the file invalid. */
    private val INLINE = Regex("""^${key("mcp_servers")}(?:=|\.${key(NAME)}[.=]).*""")
    private val INLINE_IN_SERVERS = Regex("""^${key(NAME)}[.=].*""")

    fun withDockside(config: String, launch: ClaudeSetup.Launch): String {
        val kept = mutableListOf<String>()
        var header: String? = null
        for (line in config.lines()) {
            if (HEADER.matches(line)) header = line
            if (header == null && INLINE.matches(line) || header != null && SERVERS.matches(header) && INLINE_IN_SERVERS.matches(line)) {
                throw IllegalStateException("Codex's configuration sets its servers on one line, which Dockside does not change. Remove dockside from it, or add it yourself with:\ncodex mcp add $NAME -- ${launch.display()}")
            }
            if (header == null || !OURS.matches(header)) kept += line
        }
        val table = listOf(
            "[mcp_servers.$NAME]",
            "command = ${string(launch.command)}",
            "args = [${launch.args.joinToString(", ", transform = ::string)}]",
            // The first start may download the package, and a native build takes minutes: Codex gives them 10 s and 60 s.
            "startup_timeout_sec = 60",
            "tool_timeout_sec = 1200",
            "",
            "[mcp_servers.$NAME.env]",
            "PATH = ${string(launch.path)}",
        )
        val before = kept.joinToString("\n").trimEnd()
        return (if (before.isEmpty()) "" else before + "\n\n") + table.joinToString("\n") + "\n"
    }

    private fun string(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
