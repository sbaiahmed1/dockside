package dev.dockside.health

import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.dockside.project.AppRunner
import dev.dockside.project.NodeCommands
import dev.dockside.project.RnProjectDetector

/** Expo's own project checks (`npx expo-doctor`), run from the IDE. */
object ExpoDoctor {
    data class Report(val exitCode: Int, val output: String) {
        val passed: Boolean get() = exitCode == 0
        /** "20/20 checks passed" or "2 checks failed", from the output. */
        val summary: String get() = Regex("""\d+/\d+ checks passed[^\n]*|\d+ checks? failed[^\n]*""").find(output)?.value ?: if (passed) "No issues found" else "Issues found"
    }

    /** Runs expo-doctor in the app's folder (it downloads expo-doctor the first time). */
    fun run(project: Project): Report? {
        val app = AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project) ?: return null
        if (app.expoVersion == null) return null
        val line = NodeCommands(project, app).shell("npx --yes expo-doctor", mapOf("EXPO_NO_TELEMETRY" to "1", "CI" to "1"))
        val output = CapturingProcessHandler(line).runProcess(5 * 60_000)
        return Report(output.exitCode, (output.stdout + output.stderr).replace(Regex("\u001B\\[[0-9;]*m"), "").trim())
    }
}

/** Tools → Run Expo Doctor. */
class RunExpoDoctorAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Running expo-doctor", true) {
            override fun run(indicator: ProgressIndicator) {
                val report = ExpoDoctor.run(project)
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    if (report == null) Messages.showInfoMessage(project, "This is not an Expo project.", "Expo Doctor")
                    else Messages.showMessageDialog(project, report.output.takeLast(6000), "Expo Doctor: ${report.summary}",
                        if (report.passed) Messages.getInformationIcon() else Messages.getWarningIcon())
                }
            }
        })
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
