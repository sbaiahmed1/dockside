package dev.dockside.ide

import com.intellij.ide.CliResult
import com.intellij.openapi.application.ApplicationStarter
import com.intellij.openapi.application.ex.ApplicationEx
import com.intellij.openapi.application.ex.ApplicationManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ex.ProjectManagerEx
import dev.dockside.a11y.HeadlessAudit
import dev.dockside.debugger.DebugService
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.host.getInstance
import java.io.File
import java.nio.file.Path

/** `dockside-a11y`: the command-line entry (see [HeadlessAudit]). */
class DocksideAuditStarter : ApplicationStarter {
    override val isHeadless: Boolean get() = true

    // Off the UI thread: the audit waits for builds and devices.
    override val requiredModality: Int get() = ApplicationStarter.NOT_IN_EDT

    override fun main(args: List<String>) = kotlinx.coroutines.runBlocking { start(args) }

    private suspend fun start(args: List<String>) {
        val (options, problem) = HeadlessAudit.parse(args.drop(1), System.getProperty("user.dir"))
        val code = if (options == null) {
            println(problem)
            println(HeadlessAudit.USAGE)
            2
        } else {
            val project = ProjectManagerEx.getInstanceEx().openProjectAsync(Path.of(options.project), com.intellij.ide.impl.OpenProjectTask { })
            if (project == null) {
                println("Could not open ${options.project}")
                3
            } else {
                runCatching { audit(project, options) { println(it) } }.getOrElse {
                    println("The audit failed: $it")
                    3
                }
            }
        }
        ApplicationManagerEx.getApplicationEx().exit(ApplicationEx.FORCE_EXIT or ApplicationEx.EXIT_CONFIRMED, code)
    }

    override fun canProcessExternalCommandLine(): Boolean = true

    /** With the IDE already running: the audit runs there, in the project when it is open. */
    override suspend fun processExternalCommandLine(args: List<String>, currentDirectory: String?): CliResult {
        val (options, problem) = HeadlessAudit.parse(args.drop(1), currentDirectory)
        if (options == null) return CliResult(2, "$problem\n${HeadlessAudit.USAGE}")
        val project = ProjectManager.getInstance().openProjects.firstOrNull { p -> p.basePath?.let { File(it).canonicalPath } == options.project }
            ?: ProjectManagerEx.getInstanceEx().openProjectAsync(Path.of(options.project), com.intellij.ide.impl.OpenProjectTask { })
            ?: return CliResult(3, "Could not open ${options.project}")
        val output = StringBuilder()
        val code = runCatching { audit(project, options) { output.appendLine(it) } }.getOrElse {
            output.appendLine("The audit failed: $it")
            3
        }
        return CliResult(code, output.toString())
    }

    /** The IDE's debugger stays detached: nobody is there to use it, and it must not stop the app. */
    private suspend fun audit(project: Project, options: HeadlessAudit.Options, log: (String) -> Unit): Int {
        DebugService.getInstance(project).autoAttach = false
        return HeadlessAudit.run(project.dockside, options, log)
    }
}
