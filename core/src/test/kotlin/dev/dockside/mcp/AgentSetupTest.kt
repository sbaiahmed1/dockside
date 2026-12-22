package dev.dockside.mcp

import dev.dockside.mcp.AgentSetup.Agent
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSetupTest {
    private val home = Files.createTempDirectory("agents").toFile()
    private val env = mutableMapOf<String, String>()
    private val places = AgentSetup.Places(home, { env[it] }, File(home, "Applications"))
    private val launch = ClaudeSetup.Launch("/n/npx", listOf("-y", "dockside-mcp"), "/n:/usr/bin")

    @After
    fun clean() {
        home.deleteRecursively()
    }

    private fun json(file: File) = Json.parseToJsonElement(file.readText()).jsonObject

    @Test
    fun `finds the agents this Mac has, also moved by their variables`() {
        assertEquals(emptyList<Agent>(), AgentSetup.found(places))
        for (f in listOf("Applications/Cursor.app", ".codex", ".copilot", ".config/github-copilot/intellij")) File(home, f).mkdirs()
        assertEquals(Agent.entries.toList(), AgentSetup.found(places))
        env["CODEX_HOME"] = File(home, "elsewhere").path
        assertTrue(Agent.CODEX !in AgentSetup.found(places))
        assertEquals(File(home, "elsewhere/config.toml"), Agent.CODEX.config(places))
        assertEquals(Agent.CODEX, AgentSetup.find("codex"))
        assertEquals(null, AgentSetup.find("nope"))
    }

    @Test
    fun `adds Dockside the way each agent writes its servers`() {
        fun server(agent: Agent, key: String): JsonObject {
            assertTrue(agent.add(launch, places).getOrThrow().startsWith("Added to ${agent.label} for all your projects."))
            return json(agent.config(places))[key]!!.jsonObject["dockside"]!!.jsonObject
        }
        val rest = """"command":"/n/npx","args":["-y","dockside-mcp"],"env":{"PATH":"/n:/usr/bin"}"""
        assertEquals("""{"type":"stdio",$rest}""", server(Agent.CURSOR, "mcpServers").toString())
        assertEquals("""{"type":"local",$rest,"tools":["*"]}""", server(Agent.COPILOT_CLI, "mcpServers").toString())
        assertEquals("""{"type":"stdio",$rest}""", server(Agent.COPILOT_JETBRAINS, "servers").toString())
    }

    @Test
    fun `keeps the other servers, and a copy of the file that nobody else can read`() {
        val file = Agent.CURSOR.config(places).apply { parentFile.mkdirs(); writeText("""{"mcpServers":{"other":{"url":"https://x"},"dockside":{"command":"old"}},"more":1}""") }
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
        val old = file.readText()
        Agent.CURSOR.add(launch, places).getOrThrow()
        assertEquals(setOf("mcpServers", "more"), json(file).keys)
        assertEquals("""{"url":"https://x"}""", json(file)["mcpServers"]!!.jsonObject["other"].toString())
        val copy = File(file.path + ".bak")
        assertEquals(old, copy.readText())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy.toPath())))
    }

    @Test
    fun `leaves a file it cannot read alone`() {
        val file = Agent.COPILOT_JETBRAINS.config(places).apply { parentFile.mkdirs() }
        for ((text, why) in listOf("{ // note\n}" to "isn't valid JSON", """{"servers":[]}""" to "isn't an object")) {
            file.writeText(text)
            assertTrue(Agent.COPILOT_JETBRAINS.add(launch, places).exceptionOrNull()!!.message!!.contains(why))
            assertEquals(text, file.readText())
        }
    }

    private val table = """
        [mcp_servers.dockside]
        command = "/n/npx"
        args = ["-y", "dockside-mcp"]
        startup_timeout_sec = 60
        tool_timeout_sec = 1200

        [mcp_servers.dockside.env]
        PATH = "/n:/usr/bin"
    """.trimIndent() + "\n"

    @Test
    fun `adds a table to Codex's configuration after the others`() {
        assertEquals(table, CodexConfig.withDockside("", launch))
        val others = "model = \"x\" # mine\n\n[mcp_servers.dockside-other]\ncommand = \"a\""
        val once = CodexConfig.withDockside(others, launch)
        assertEquals("$others\n\n$table", once)
        assertEquals(once, CodexConfig.withDockside(once, launch))
        assertEquals("command = \"/a \\\"b\\\"\\\\c\"", CodexConfig.withDockside("", launch.copy(command = "/a \"b\"\\c")).lines()[1])
    }

    @Test
    fun `changes in Codex's entry only how Dockside is started`() {
        val old = """
            [mcp_servers."dockside"] # ours
            # only looking
            command = "old"
            enabled_tools = ["rn_screen"]
            args = [
              "a]", # one
              "b",
            ]
            tool_timeout_sec = 30

            [mcp_servers.dockside.tools.rn_tap]
            approval_mode = "approve"

            [mcp_servers.dockside.env]
            # for the tests
            DOCKSIDE_PROJECT = "/w"
            PATH = "/old"

            [other]
            command = "kept"
        """.trimIndent()
        val expected = """
            [mcp_servers."dockside"] # ours
            command = "/n/npx"
            args = ["-y", "dockside-mcp"]
            startup_timeout_sec = 60
            # only looking
            enabled_tools = ["rn_screen"]
            tool_timeout_sec = 30

            [mcp_servers.dockside.tools.rn_tap]
            approval_mode = "approve"

            [mcp_servers.dockside.env]
            PATH = "/n:/usr/bin"
            # for the tests
            DOCKSIDE_PROJECT = "/w"

            [other]
            command = "kept"
        """.trimIndent() + "\n"
        assertEquals(expected, CodexConfig.withDockside(old, launch))
        assertEquals(expected, CodexConfig.withDockside(expected, launch))
    }

    @Test
    fun `text and arrays over several lines are not taken for tables or keys`() {
        val q = "\"\"\""
        val text = "notes = ${q}write\n[mcp_servers.dockside]\ncommand = \"mine\" \\$q\n$q\nmore = '''\n[mcp_servers]\ndockside = 1'''"
        assertEquals("$text\n\n$table", CodexConfig.withDockside(text, launch))

        val old = "[mcp_servers.dockside]\nargs = [\n  ${q}arg [\n$q, # ]\n  'it]',\n]\nenabled_tools = [\n  \"rn_tap\",\n]"
        assertEquals(
            table.replace("tool_timeout_sec = 1200\n", "tool_timeout_sec = 1200\nenabled_tools = [\n  \"rn_tap\",\n]\n"),
            CodexConfig.withDockside(old, launch),
        )
        for (broken in listOf("a = [1", "a = ${q}b", "a = \"b\nc = \"d\"")) assertTrue(runCatching { CodexConfig.withDockside(broken, launch) }.exceptionOrNull()!!.message!!.contains("isn't valid TOML"))
    }

    @Test
    fun `changes in a JSON entry only how Dockside is started`() {
        val file = Agent.COPILOT_CLI.config(places).apply { parentFile.mkdirs() }
        file.writeText("""{"mcpServers":{"dockside":{"type":"http","url":"http://x","headers":{},"tools":["rn_screen"],"timeout":9,"env":{"DOCKSIDE_PROJECT":"/w","PATH":"/old"}}}}""")
        Agent.COPILOT_CLI.add(launch, places).getOrThrow()
        assertEquals("""{"type":"local","command":"/n/npx","args":["-y","dockside-mcp"],"env":{"DOCKSIDE_PROJECT":"/w","PATH":"/n:/usr/bin"},"tools":["rn_screen"],"timeout":9}""",
            json(file)["mcpServers"]!!.jsonObject["dockside"].toString())
    }

    @Test
    fun `refuses a Codex configuration that a table would make invalid`() {
        for (text in listOf("mcp_servers = { a = { command = \"x\" } }", "mcp_servers.dockside.command = \"x\"", "[mcp_servers]\ndockside = { command = \"x\" }", "[mcp_servers.dockside]\nenv = { A = \"b\" }")) {
            val e = runCatching { CodexConfig.withDockside(text, launch) }.exceptionOrNull()
            assertTrue(text, e!!.message!!.endsWith("codex mcp add dockside -- /n/npx -y dockside-mcp"))
        }
        // Other servers under one header, and another table's own "dockside", are fine beside it.
        CodexConfig.withDockside("[mcp_servers]\nother = { command = \"x\" }\n[x]\ndockside = 1", launch)
    }
}
