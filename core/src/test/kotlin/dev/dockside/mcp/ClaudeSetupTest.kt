package dev.dockside.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeSetupTest {
    private val dir = Files.createTempDirectory("claude-setup").toFile()

    @After
    fun clean() {
        dir.deleteRecursively()
    }

    private fun executable(path: String, text: String = "#!/bin/sh\n"): File =
        File(dir, path).apply { parentFile.mkdirs(); writeText(text); setExecutable(true) }

    @Test
    fun `starts a globally installed copy directly, else the published package through npx`() {
        val node = executable("node/bin/node")
        executable("node/bin/npx")
        val viaNpx = ClaudeSetup.launch(node.path, path = "")
        assertEquals(File(dir, "node/bin/npx").path, viaNpx.command)
        assertEquals(listOf("-y", "dockside-mcp"), viaNpx.args)
        assertTrue(viaNpx.path.startsWith(File(dir, "node/bin").path))

        // npm install -g links bin/dockside-mcp to the package's script.
        val script = executable("node/lib/node_modules/dockside-mcp/dist/index.js", "#!/usr/bin/env node\n")
        Files.createSymbolicLink(File(dir, "node/bin/dockside-mcp").toPath(), script.toPath())
        val installed = ClaudeSetup.launch(node.path, path = "")
        assertEquals(node.path, installed.command)
        assertEquals(listOf(script.canonicalPath), installed.args)

        assertEquals(
            listOf("claude", "mcp", "add", "--scope", "user", "dockside", "--", node.path, script.canonicalPath),
            ClaudeSetup.claudeCodeCommand(installed),
        )
    }

    @Test
    fun `adds Dockside to Claude Desktop's configuration and keeps the rest`() {
        val launch = ClaudeSetup.Launch("/n/npx", listOf("-y", "dockside-mcp"), "/n:/usr/bin")
        val existing = """{"mcpServers":{"other":{"command":"x"},"dockside":{"command":"old"}},"globalShortcut":"Cmd+Space"}"""
        val merged = Json.parseToJsonElement(ClaudeSetup.withDockside(existing, launch)).jsonObject
        assertEquals("Cmd+Space", merged["globalShortcut"]!!.jsonPrimitive.content)
        val servers = merged["mcpServers"]!!.jsonObject
        assertEquals("x", servers["other"]!!.jsonObject["command"]!!.jsonPrimitive.content)
        val dockside = servers["dockside"]!!.jsonObject
        assertEquals("/n/npx", dockside["command"]!!.jsonPrimitive.content)
        assertEquals(listOf("-y", "dockside-mcp"), dockside["args"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("/n:/usr/bin", dockside["env"]!!.jsonObject["PATH"]!!.jsonPrimitive.content)

        // No configuration yet: one with only Dockside.
        assertEquals(setOf("dockside"), Json.parseToJsonElement(ClaudeSetup.withDockside(null, launch)).jsonObject["mcpServers"]!!.jsonObject.keys)

        val file = File(dir, "Claude/claude_desktop_config.json").apply { parentFile.mkdirs(); writeText(existing) }
        assertTrue(ClaudeSetup.addToClaudeDesktop(launch, file).isSuccess)
        assertEquals(existing, File(file.path + ".bak").readText())
        assertTrue(file.readText().contains("dockside-mcp"))

        file.writeText("{ broken")
        val refused = ClaudeSetup.addToClaudeDesktop(launch, file)
        assertTrue(refused.exceptionOrNull()!!.message!!.contains("isn't valid JSON"))
        assertEquals("{ broken", file.readText())
    }

    @Test
    fun `adds Dockside to Claude Code with its command, replacing an earlier entry`() {
        val log = File(dir, "calls.txt")
        val claude = executable("bin/claude", "#!/bin/sh\necho \"$@\" >> '${log.path}'\n")
        val launch = ClaudeSetup.Launch("/n/npx", listOf("-y", "dockside-mcp"), "/usr/bin:/bin")
        val result = ClaudeSetup.addToClaudeCode(launch, claude, File(dir, "skill"))
        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertEquals(
            listOf("mcp remove --scope user dockside", "mcp add --scope user dockside -- /n/npx -y dockside-mcp"),
            log.readLines(),
        )

        val failing = executable("bin/claude-failing", "#!/bin/sh\necho 'not logged in' >&2\nexit 1\n")
        assertEquals("not logged in", ClaudeSetup.addToClaudeCode(launch, failing, File(dir, "no-skill")).exceptionOrNull()?.message)

        val missing = ClaudeSetup.addToClaudeCode(launch, null, File(dir, "no-skill")).exceptionOrNull()!!.message!!
        assertTrue(missing, missing.contains("claude mcp add --scope user dockside -- /n/npx -y dockside-mcp"))
    }

    @Test
    fun `finds Claude Desktop's configuration on macOS, Windows and Linux`() {
        assertEquals(File("/Users/me/Library/Application Support/Claude/claude_desktop_config.json"), ClaudeSetup.claudeDesktopConfig("Mac OS X", "/Users/me", null))
        assertEquals(File("C:/Users/me/AppData/Roaming/Claude/claude_desktop_config.json"), ClaudeSetup.claudeDesktopConfig("Windows 11", "C:/Users/me", "C:/Users/me/AppData/Roaming"))
        assertEquals(File("/home/me/.config/Claude/claude_desktop_config.json"), ClaudeSetup.claudeDesktopConfig("Linux", "/home/me", null))
    }
}
