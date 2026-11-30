package dev.dockside.project

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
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
        fun folder(): File = File(PathManager.getLogPath(), "dockside")

        fun fileFor(project: Project, kind: String): File =
            File(folder(), "$kind-${project.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}.log")

        /** Starts a new log for [kind] ("build", "metro") with the command line as its header. */
        fun start(project: Project, kind: String, commandLine: String): RunLog {
            val file = fileFor(project, kind)
            val writer = runCatching {
                file.parentFile.mkdirs()
                if (file.exists()) file.renameTo(File(file.parentFile, file.nameWithoutExtension + ".1.log").also { it.delete() })
                file.bufferedWriter()
            }.onFailure { thisLogger().info("Could not write ${file.path}", it) }.getOrNull()
            return RunLog(file, writer).also { it.append("--- ${now()}  ${project.basePath}\n$ $commandLine\n\n") }
        }

        /** Adds another command's output to the current log of [kind] (a build's prebuild step, then the build). */
        fun next(project: Project, kind: String, commandLine: String): RunLog {
            val file = fileFor(project, kind)
            val writer = runCatching { file.parentFile.mkdirs(); java.io.FileWriter(file, true).buffered() }.getOrNull()
            return RunLog(file, writer).also { it.append("\n--- ${now()}\n$ $commandLine\n\n") }
        }

        private fun now() = LocalDateTime.now().withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME).replace('T', ' ')
    }
}
