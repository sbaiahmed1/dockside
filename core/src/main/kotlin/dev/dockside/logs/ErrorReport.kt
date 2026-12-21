package dev.dockside.logs

import dev.dockside.cdp.StackFrame
import java.io.File

/**
 * The text of a JavaScript error for a person or an AI chat: its message, the project's own frames (paths from the
 * app's folder) and the screen it happened on. The VS Code extension builds the same text in
 * `vscode/src/chat/errorReport.ts`.
 */
object ErrorReport {
    /** Project frames listed, as the Logs panels show. */
    const val MAX_FRAMES = 8

    fun relativePath(file: String, root: File?): String {
        // A frame's file has "/" on every system.
        val base = root?.invariantSeparatorsPath?.trimEnd('/')?.plus('/') ?: return file
        return if (file.startsWith(base)) file.removePrefix(base) else file
    }

    /** The project's own frames, innermost first; the error's own location when the stack has none. */
    fun projectFrames(entry: LogEntry): List<StackFrame> {
        val frames = entry.stack.filter { it.isProjectSource }
        if (frames.isNotEmpty()) return frames.take(MAX_FRAMES)
        return listOfNotNull(entry.location?.takeIf { it.isProjectSource })
    }

    /** Frame columns are zero-based; people read them from 1, as the editors' consoles do. */
    private fun frameText(f: StackFrame, root: File?) =
        "    at ${f.functionName.ifEmpty { "(anonymous)" }} (${relativePath(f.file, root)}:${f.line}:${f.column + 1})"

    /** The error as it would be pasted into an issue. */
    fun text(entry: LogEntry, root: File? = null, route: String? = null): String {
        val ours = entry.stack.count { it.isProjectSource }
        val others = entry.stack.size - ours
        val lines = mutableListOf(entry.text.trimEnd())
        projectFrames(entry).mapTo(lines) { frameText(it, root) }
        val left = listOfNotNull(
            (ours - MAX_FRAMES).takeIf { it > 0 }?.let { "$it more of the project's frames" },
            others.takeIf { it > 0 }?.let { "$it frame${if (it == 1) "" else "s"} in libraries and React Native" },
        )
        if (left.isNotEmpty()) lines += "    (${left.joinToString(" and ")} left out)"
        if (!route.isNullOrEmpty()) lines += listOf("", "Screen: $route")
        return lines.joinToString("\n")
    }

    /** What an AI chat is asked: fix the error where the app's own code threw it. */
    fun fixPrompt(entry: LogEntry, root: File? = null, route: String? = null): String {
        val where = projectFrames(entry).firstOrNull()
        val intro = if (where != null) "My React Native app threw this error at ${relativePath(where.file, root)}:${where.line}. Find the cause and fix it."
        else "My React Native app threw this error. Find the cause and fix it."
        return "$intro\n\n```\n${text(entry, root, route)}\n```"
    }
}
