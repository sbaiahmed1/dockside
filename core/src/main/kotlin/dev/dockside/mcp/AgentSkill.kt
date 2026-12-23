package dev.dockside.mcp

import dev.dockside.core.host.Dockside
import dev.dockside.core.host.docksideLog
import java.io.File

/**
 * Dockside's one skill (`packages/mcp/skills/dockside`): how to combine the tools for a job. An agent reads its
 * description at all times, `SKILL.md` when the job fits, and a file under `references` only when it gets there.
 */
object AgentSkill {
    internal val FILES = listOf("SKILL.md", "references/network.md", "references/performance.md", "references/release.md", "references/test.md")
    private const val NAME = "dockside"

    /** Where Codex, Cursor and GitHub Copilot CLI all look for a user's skills. */
    fun shared(home: File = File(System.getProperty("user.home"))) = File(home, ".agents/skills/$NAME")

    fun claude(home: File = File(System.getProperty("user.home")), config: String? = Dockside.host.shellEnv("CLAUDE_CONFIG_DIR")) =
        File(config?.takeIf { it.isNotBlank() }?.let(::File) ?: File(home, ".claude"), "skills/$NAME")

    internal fun text(file: String): String = AgentSkill::class.java.getResource("/skills/$NAME/$file")!!.readText()

    /** Writes the skill to [folder], over an earlier version of it. Returns what to tell the user: the tools work without it. */
    fun install(folder: File): String = try {
        for (f in FILES) File(folder, f).apply { parentFile.mkdirs() }.writeText(text(f))
        "Its skill is in $folder."
    } catch (e: java.io.IOException) {
        docksideLog().info("Could not write the skill", e)
        "Its skill could not be written to $folder: ${e.message}"
    }
}
