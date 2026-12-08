package dev.dockside.project

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.Dockside
import dev.dockside.core.host.docksideLog
import java.io.File
import java.io.Writer
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The whole output of a build or bundler run, written to `<IDE log folder>/dockside/<kind>-<project>.log`
 * (Help | Show Log in Finder). Each run replaces the file; the previous one is kept as `.1.log`.
 */
class RunLog private constructor(val file: File, private val writer: Writer?) {
    @Synchronized
    fun append(text: String) {
        runCatching { writer?.apply { write(text); flush() } }
    }

    @Synchronized
    fun close(exitCode: Int?) {
        append("\n--- ${now()}  " + (exitCode?.let { "exit code $it" } ?: "stopped") + " ---\n")
        runCatching { writer?.close() }
    }

    companion object {
        fun folder(): File = File(Dockside.host.logDir, "dockside")

        fun fileFor(ctx: DocksideContext, kind: String): File =
            File(folder(), "$kind-${ctx.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}.log")

        /** Starts a new log for [kind] ("build", "metro") with the command line as its header. */
        fun start(ctx: DocksideContext, kind: String, commandLine: String): RunLog {
            val file = fileFor(ctx, kind)
            val writer = runCatching {
                file.parentFile.mkdirs()
                if (file.exists()) file.renameTo(File(file.parentFile, file.nameWithoutExtension + ".1.log").also { it.delete() })
                file.bufferedWriter()
            }.onFailure { docksideLog().info("Could not write ${file.path}", it) }.getOrNull()
            return RunLog(file, writer).also { it.append("--- ${now()}  ${ctx.root?.path}\n$ $commandLine\n\n") }
        }

        /** Adds another command's output to the current log of [kind] (a build's prebuild step, then the build). */
        fun next(ctx: DocksideContext, kind: String, commandLine: String): RunLog {
            val file = fileFor(ctx, kind)
            val writer = runCatching { file.parentFile.mkdirs(); java.io.FileWriter(file, true).buffered() }.getOrNull()
            return RunLog(file, writer).also { it.append("\n--- ${now()}\n$ $commandLine\n\n") }
        }

        private fun now() = LocalDateTime.now().withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME).replace('T', ' ')
    }
}
