package dev.dockside.mcp

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSkillTest {
    private val source = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "packages/mcp").isDirectory }.resolve("packages/mcp/skills/dockside")

    @Test
    fun `installs every file of the skill, over an earlier version`() {
        assertEquals(source.walkTopDown().filter { it.isFile }.map { it.relativeTo(source).path }.toSet(), AgentSkill.FILES.toSet())
        val dir = Files.createTempDirectory("skill").toFile()
        try {
            val folder = File(dir, "skills/dockside").apply { mkdirs() }
            File(folder, "SKILL.md").writeText("old")
            assertEquals("Its skill is in $folder.", AgentSkill.install(folder))
            for (f in AgentSkill.FILES) assertEquals(File(source, f).readText(), File(folder, f).readText())
            val file = File(dir, "file").apply { writeText("") }
            assertTrue(AgentSkill.install(File(file, "dockside")).startsWith("Its skill could not be written to"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `is found by its name, and names only tools and files there are`() {
        val skill = AgentSkill.text("SKILL.md")
        val (name, description) = Regex("""^---\nname: (.+)\ndescription: (.+)\n---\n""").find(skill)!!.destructured
        assertEquals("dockside", name)
        assertTrue("${description.length}", description.length <= 1024)
        val all = AgentSkill.FILES.joinToString("\n") { AgentSkill.text(it) }
        val tools = Regex("""\brn_\w+[a-z]""").findAll(all).map { it.value }.toSet()
        assertEquals(emptySet<String>(), tools - DocksideTools.all.map { it.name }.toSet())
        assertEquals(AgentSkill.FILES.drop(1), Regex("""\]\((references/[^)]+)\)""").findAll(skill).map { it.groupValues[1] }.distinct().toList())
    }

    @Test
    fun `Claude's folder follows its variable`() {
        val home = File("/h")
        assertEquals(File("/h/.claude/skills/dockside"), AgentSkill.claude(home, null))
        assertEquals(File("/c/skills/dockside"), AgentSkill.claude(home, "/c"))
        assertEquals(File("/h/.agents/skills/dockside"), AgentSkill.shared(home))
    }
}
