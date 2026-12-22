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
            // GitHub documents that folder for its CLI only.
            override val skills get() = false
            override fun with(config: String?, launch: ClaudeSetup.Launch) = withServer(config, "servers", entry(launch, "stdio"), label)
        };

        /** The file it reads for every project. */
        abstract fun config(places: Places = Places()): File

        /** [config] (null when there is none yet) with Dockside added, or its entry replaced. */
        abstract fun with(config: String?, launch: ClaudeSetup.Launch): String

        /** Whether this Mac has it: its folder is there. */
        open fun found(places: Places = Places()): Boolean = config(places).parentFile.isDirectory

        /** Whether it reads the skills in `~/.agents/skills`. */
        open val skills: Boolean get() = true

        /** Adds Dockside for all projects, keeping a copy of the previous file. Returns what to tell the user. */
        fun add(launch: ClaudeSetup.Launch, places: Places = Places()): Result<String> = runCatching {
            write(config(places)) { with(it, launch) }
            "Added to $label for all your projects. $after" + if (skills) "\n" + AgentSkill.install(AgentSkill.shared(places.home)) else ""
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
        val updated = JsonObject(root + (key to JsonObject(servers + (ClaudeSetup.SERVER_NAME to merged(servers[ClaudeSetup.SERVER_NAME] as? JsonObject, entry)))))
        return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), updated) + "\n"
    }
}

/** What says how a server is started or reached: ours to write. The rest of an entry, such as the tools allowed, is the user's. */
private val STARTS = setOf("type", "command", "args", "url", "headers")

/** [old] with the start of [entry]: what the user set beside it stays. */
private fun merged(old: JsonObject?, entry: JsonObject): JsonObject {
    val mine = old.orEmpty().filterKeys { it !in STARTS && it != "env" }
    val env = JsonObject((old?.get("env") as? JsonObject).orEmpty() + (entry["env"] as? JsonObject).orEmpty())
    return JsonObject(entry + mine + ("env" to env))
}

/** Codex's `config.toml`, changed as text so that comments and layout stay. */
internal object CodexConfig {
    private const val NAME = ClaudeSetup.SERVER_NAME
    private fun key(name: String) = """\s*(?:$name|"$name"|'$name')\s*"""
    private fun table(vararg names: String) = Regex("""^\s*\[${names.joinToString("\\.") { key(it) }}]\s*(?:#.*)?$""")
    private val HEADER = Regex("""^\s*\[.*""", RegexOption.DOT_MATCHES_ALL)
    private val SERVER = table("mcp_servers", NAME)
    private val ENV = table("mcp_servers", NAME, "env")
    private val SERVERS = table("mcp_servers")

    /** What says how the server is started or reached: ours to write. Approvals, allowed tools and the like are the user's. */
    private val STARTS = setOf("command", "args", "url", "bearer_token_env_var", "http_headers", "env_http_headers")
    /** The first start may download the package, and a native build takes minutes: Codex gives them 10 s and 60 s. */
    private val TIMEOUTS = listOf("startup_timeout_sec" to 60, "tool_timeout_sec" to 1200)

    /** Dockside, all servers or its environment written without a table of their own: a table added beside them would make the file invalid. */
    private val INLINE = Regex("""^${key("mcp_servers")}(?:=|\.${key(NAME)}[.=]).*""", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_IN_SERVERS = Regex("""^${key(NAME)}[.=].*""", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_ENV = Regex("""^${key("env")}[.=].*""", RegexOption.DOT_MATCHES_ALL)

    /** A table: its [header] line (null before the first) and the [statements] under it. */
    private class Table(val header: String?, val lines: MutableList<String> = mutableListOf()) {
        fun isA(pattern: Regex) = header != null && pattern.matches(header)
    }

    fun withDockside(config: String, launch: ClaudeSetup.Launch): String {
        val tables = mutableListOf(Table(null))
        for (line in statements(config.trimEnd())) if (HEADER.matches(line)) tables += Table(line) else tables.last().lines += line
        val inline = tables.any { t ->
            val pattern = when { t.header == null -> INLINE; t.isA(SERVERS) -> INLINE_IN_SERVERS; t.isA(SERVER) -> INLINE_ENV; else -> return@any false }
            t.lines.any(pattern::matches)
        }
        if (inline) throw IllegalStateException("Codex's configuration sets dockside, or all its servers, in a way Dockside does not change. Remove dockside from it, or add it yourself with:\ncodex mcp add $NAME -- ${launch.display()}")

        val server = tables.firstOrNull { it.isA(SERVER) } ?: Table("[mcp_servers.$NAME]").also { added(tables, it) }
        for (key in STARTS) server.remove(key)
        server.lines.addAll(0, listOf("command = ${string(launch.command)}", "args = [${launch.args.joinToString(", ", transform = ::string)}]") +
            TIMEOUTS.filter { (key, _) -> server.lines.none { assigns(it, key) } }.map { (key, value) -> "$key = $value" })
        val env = tables.firstOrNull { it.isA(ENV) } ?: Table("[mcp_servers.$NAME.env]").also { added(tables, it) }
        env.remove("PATH")
        env.lines.add(0, "PATH = ${string(launch.path)}")
        return tables.flatMap { listOfNotNull(it.header) + it.lines }.joinToString("\n").trim('\n') + "\n"
    }

    /** Puts [table] at the end, after an empty line. */
    private fun added(tables: MutableList<Table>, table: Table) {
        val last = tables.last()
        if ((last.header != null || last.lines.any { it.isNotBlank() }) && last.lines.lastOrNull()?.isBlank() != true) last.lines += ""
        tables += table
    }

    private fun assigns(line: String, key: String) = Regex("""^${key(key)}=.*""", RegexOption.DOT_MATCHES_ALL).matches(line)

    private fun Table.remove(key: String) {
        lines.removeAll { assigns(it, key) }
    }

    /** [config] by line, a value that goes on over several lines (an array, a string in three quotes) kept with its key. */
    private fun statements(config: String): List<String> {
        val found = mutableListOf<String>()
        var start = 0
        var open = 0
        var quote: String? = null
        var i = 0
        while (i < config.length) {
            val c = config[i]
            val inside = quote
            when {
                inside != null -> when {
                    c == '\\' && inside[0] == '"' -> i++
                    // Only one in three quotes goes on over lines.
                    c == '\n' && inside.length == 1 -> throw invalid()
                    config.startsWith(inside, i) -> {
                        i += inside.length - 1
                        // Up to two more quotes at the end belong to the text.
                        if (inside.length == 3) while (config.getOrNull(i + 1) == inside[0]) i++
                        quote = null
                    }
                }
                c == '"' || c == '\'' -> {
                    quote = "$c$c$c".takeIf { config.startsWith(it, i) } ?: "$c"
                    i += quote.length - 1
                }
                c == '#' -> while (i + 1 < config.length && config[i + 1] != '\n') i++
                c == '[' || c == '{' -> open++
                c == ']' || c == '}' -> open--
                c == '\n' && open <= 0 -> {
                    found += config.substring(start, i).removeSuffix("\r")
                    start = i + 1
                    open = 0
                }
            }
            i++
        }
        if (quote != null || open > 0) throw invalid()
        return found + config.substring(start)
    }

    private fun invalid() = IllegalStateException("Codex's configuration isn't valid TOML; fix it first.")

    private fun string(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
